@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.MqttDecodeException
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.InvalidTopicAlias
import com.ditchoom.mqtt.client.LateDuplicateAck
import com.ditchoom.mqtt.client.MalformedPacket
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.ReceiveMaximumExceeded
import com.ditchoom.mqtt.client.ReservedAckCode
import com.ditchoom.mqtt.client.SessionPresentAfterCleanStart
import com.ditchoom.mqtt.client.UnexpectedPacket
import com.ditchoom.mqtt.client.UnknownPacketId
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Want

/**
 * One link of an MQTT 3.1.1 or 5.0 client session. Writes CONNECT, waits a bounded time for CONNACK, then carries
 * operations and inbound messages. Inbound QoS 1/2 messages hold places in the session's ordered ring and are
 * acknowledged in arrival order once handled, with no default timeout. Everything that outlives the link is in [m].
 */
internal class MqttMachine<C>(
    private val m: MqttMachines<C>,
) : Machine,
    Probe,
    StoreAnswers {
    private val keeping = m.keeping
    private val wire = m.wire
    private val maxPacketBytes =
        m.limits.maxMessageBytes.inWholeBytes
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private val carried = CarriedIds(CarriedIds.MAX)
    private var phase = Phase.OweConnect
        set(value) {
            field = value
            if (value != Phase.Live) m.linkLive(false)
        }
    private var connectOwed = false

    // What the broker kept of the session, from CONNACK on: set before anything is written on this link.
    private lateinit var broker: SessionAtBroker

    // When this link's CONNACK was read, on the machines' count of lane events (MqttOp.ranAt): what ran before it was asked of an earlier session.
    private var acceptedAt = 0L
    private var connAckBy = 0L

    // When bytes were read last, and how a link we leave on our own account ends ([leave]): until then it is the word of our
    // own close, which the session's close limit cuts.
    private var readAt = Nanos(0)
    private var word = LastWord(wire, wire.normal, Long.MAX_VALUE)
    private var abortWith: EndCode = EndCode.None

    // Keep alive, in nanoseconds; 0 is off.
    private var keepAlive = 0L
    private var lastWrite = 0L
    private var pingOutstanding = false
    private var pingAnswerBy = 0L
    private var pingOwed = false

    // The server's Receive Maximum and how many of our QoS 1/2 PUBLISHes written on THIS link it holds (§4.9: a link's own
    // send quota; one resumed from an earlier link starts full again and is spent by the resends).
    private var quota = 0xFFFF
    private var unacked = 0
    private val linkNumber = m.nextLink()

    // What the server of this link limits us to (its CONNACK); none until it is read.
    private var limits = LinkLimits.None

    // Acknowledgements owed for retired inbound places, in order: id | qos << 16 | reason << 18.
    private val acks = IntArray(wire.inboundWindow)

    // The server's Topic Alias mappings; per link, so none carries over to the next connection.
    private val aliases = InboundAliases(wire.topicAliasMaximum)
    private var acksHead = 0
    private var acksCount = 0
    private val pubComps = IdSet()
    private val pubRels = IdQueue()
    private var resend: List<MqttOp> = emptyList()
    private var resendAt = 0

    // 3.1.1: messages past the window wait here, in arrival order, within the held-messages and held-bytes bounds.
    // Raw handles of the held packets: an array of the value class would box each one.
    private val held =
        LongArray(if (wire.pastWindow == PastWindow.Held) m.limits.maxHeldMessages else 0)
    private var heldHead = 0
    private var heldCount = 0
    private var heldBytes = 0L

    // ── bytes in ────────────────────────────────────────────────────────────────────────────────────────────────────

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        readAt = now
        if (bytes.remaining() > 0) pingOutstanding = false // any inbound byte is proof of life
        while (bytes.remaining() > 0) {
            if (phase.isEnding) {
                bytes.position(bytes.limit())
                return LastWord.DoneReading
            }
            val need =
                try {
                    wire.peek(bytes, maxPacketBytes).fold(
                        ready = { type, size ->
                            packet(input, bytes, type, size, now)
                            0
                        },
                        needAtLeast = { it },
                    )
                } catch (e: MqttDecodeException) {
                    violate(wire.violation(e.failure), MalformedPacket(e.failure))
                    0
                }
            if (need > 0) {
                if (mark == Mark.Finished) truncated(bytes, need)
                return Want.atLeast(need.bytes)
            }
        }
        // Finished at a packet boundary: the link's own end (`End.ByPeer.Finished`) follows; to MQTT a close without
        // DISCONNECT is a lost link, which the verdict says.
        return if (phase.isEnding) LastWord.DoneReading else Want.More
    }

    /** One whole packet at [bytes]' position: handle it and move past it. */
    private fun packet(
        input: Inlet,
        bytes: ReadBuffer,
        type: PacketType,
        size: Int,
        now: Nanos,
    ) {
        val live = phase == Phase.Live
        when {
            // Accepted while CONNECT still waits for room too: input never depends on output room (contract rule 3).
            type == PacketType.ConnAck && (phase == Phase.AwaitConnAck || phase == Phase.OweConnect) -> connAck(bytes, now)
            type == PacketType.PingResp -> wire.checkEmpty()
            type == PacketType.Disconnect -> {
                m.record(wire.disconnect(bytes))
                abort()
            }
            !live -> return unexpected(bytes, type, size)
            type == PacketType.Publish -> return publish(input, size, now)
            type == PacketType.PubAck || type == PacketType.PubRec || type == PacketType.PubComp -> acknowledged(type, wire.ack(bytes))
            type == PacketType.PubRel -> released(wire.ack(bytes).id)
            type == PacketType.SubAck || type == PacketType.UnsubAck -> answered(type, wire.listAck(bytes))
            else -> return unexpected(bytes, type, size)
        }
        bytes.position(bytes.position() + size)
    }

    private fun unexpected(
        bytes: ReadBuffer,
        type: PacketType,
        size: Int,
    ) {
        bytes.position(bytes.position() + size)
        violate(wire.protocolError, UnexpectedPacket(type))
    }

    private fun connAck(
        bytes: ReadBuffer,
        now: Nanos,
    ) {
        val ack = wire.connAck(bytes)
        if (!ack.accepted) {
            m.atServer.refused()
            m.record(wire.refusal(ack.reason))
            abort()
            return
        }
        // Session Present = 1 needs a session of ours to be present: a Clean Start = 1 CONNECT keeps none ([MQTT-3.2.2-1]), and a client
        // that never had an accepted link holds none ([MQTT-3.2.2-4]). The broker's claim is a violation, and the next CONNECT is clean.
        // 3.1.1 asks for a kept session from the start, so there a session present on the first link is what an earlier process left
        // behind, not a broken rule. The app takes it over by its policy, or it is wiped: then nothing of it is read or acknowledged
        // (this link says DISCONNECT now, and the input after this CONNACK is not looked at), and the next link is the clean one.
        if (ack.sessionPresent) {
            val present =
                when {
                    m.atServer.connectStart == SessionStart.Clean -> StaleSession.Refused
                    m.atServer.accepted == SessionAtServer.Accepted.Never -> wire.staleSession
                    else -> StaleSession.TakenOver
                }
            when (present) {
                StaleSession.TakenOver -> Unit
                StaleSession.Wiped -> {
                    m.atServer.startOver()
                    return replaceLink()
                }
                StaleSession.Refused -> {
                    m.atServer.startOver()
                    return violate(wire.protocolError, SessionPresentAfterCleanStart)
                }
            }
        }
        val wipedStale = m.atServer.connectStart == SessionStart.Clean && wire.staleSession == StaleSession.Wiped
        m.atServer.accept()
        // The clean link that wiped the stale session ends with its connection: it is replaced at once by the one that keeps it.
        if (wipedStale) return replaceLink()
        connectOwed = phase == Phase.OweConnect
        phase = Phase.Live
        keepAlive = ack.keepAlive(wire.keepAliveSeconds) * NANOS_PER_SECOND
        lastWrite = now.raw
        quota = ack.receiveMaximum
        unacked = 0
        broker = if (ack.sessionPresent) SessionAtBroker.Kept else SessionAtBroker.Lost
        acceptedAt = m.sends.stamp()
        limits = wire.serverLimits
        m.linkLimits(limits)
        m.linkLive(true)
        val waiting = ArrayList<MqttOp>()
        for (op in m.sends.byId) {
            when (op) {
                is PublishOp -> if (op.stage != PublishOp.Stage.Queued) waiting.add(op)
                is ListOp -> if (op.sent) waiting.add(op)
                else -> Unit
            }
        }
        waiting.sortBy { it.sentAt }
        if (ack.sessionPresent) {
            resend = waiting
        } else {
            // The server kept nothing: our sent publishes are gone (3.0.0's SessionDiscarded), and so is its record of
            // what we handled. Subscriptions are asked again.
            m.places.serverForgot()
            resend = waiting.filterIsInstance<ListOp>()
            for (op in waiting) {
                if (op is PublishOp && op !is RestoredPublish) m.sends.finish(op, MqttOutcome.of(MqttOutcome.SESSION_DISCARDED, 0))
            }
            m.sends.sendAnew(waiting.filterIsInstance<RestoredPublish>())
        }
        resend = stillWanted(resend)
        resendAt = 0
        if (keeping is Keeping.InStore) keeping.ledger.accepted()
        m.inbound.connected(ack.sessionPresent)
    }

    /**
     * [ops] without the SUBSCRIBEs and UNSUBSCRIBEs nobody wants any more, settled [MqttOutcome.WITHDRAWN]: what was written
     * on a link that is gone is not written again for a caller that left (a held filter is taken back by the op itself,
     * when the broker kept the session). The packet identifier of a dropped op is free: only PUBLISH and PUBREL are resent
     * on a reconnect (4.4.0-1), so no answer to it can come on this link.
     */
    private fun stillWanted(ops: List<MqttOp>): List<MqttOp> {
        val kept = ArrayList<MqttOp>(ops.size)
        for (op in ops) {
            if (op is ListOp && op.standing(brokerFor(op)) === Standing.Unwanted) {
                m.sends.finish(op, MqttOutcome.of(MqttOutcome.WITHDRAWN, 0))
            } else {
                kept.add(op)
            }
        }
        return kept
    }

    /**
     * What the broker holds of the session as [op] knows it: what CONNACK said for an op the lane took in before it (a
     * subscription of an earlier link); for a later one, whatever this link subscribed, which the broker holds.
     */
    private fun brokerFor(op: MqttOp): SessionAtBroker = if (op.ranAt < acceptedAt) broker else SessionAtBroker.Kept

    private fun acknowledged(
        type: PacketType,
        ack: AckView,
    ) {
        val op = m.sends.opFor(ack.id) ?: return unmatched(type, ack.id)
        if (op !is PublishOp) return
        val failed = ack.reason >= 0x80
        when (type) {
            PacketType.PubAck ->
                if (op.qos == QoS.AtLeastOnce && op.stage == PublishOp.Stage.Sent) {
                    release(op)
                    m.sends.finish(op, MqttOutcome.of(if (failed) MqttOutcome.REFUSED else MqttOutcome.ACKED, ack.reason))
                }
            PacketType.PubRec ->
                if (op.qos == QoS.ExactlyOnce && op.stage == PublishOp.Stage.Sent) {
                    if (failed) {
                        release(op)
                        m.sends.finish(op, MqttOutcome.of(MqttOutcome.REFUSED, ack.reason))
                    } else {
                        op.stage = PublishOp.Stage.Released
                        m.session.reach(op.seq, MqttOutcome.of(MqttOutcome.RECEIVED, ack.reason).outcome())
                        // A restarted session says PUBREL for an identifier alone in any case.
                        val waits = keeping is Keeping.InStore && op.keeps == PublishOp.Keeps.Message
                        if (keeping is Keeping.InStore && waits) keeping.ledger.serverHas(op) else pubRels.add(ack.id)
                    }
                }
            else ->
                if (op.stage == PublishOp.Stage.Released) {
                    release(op)
                    pubRels.remove(ack.id)
                    m.sends.finish(op, MqttOutcome.of(MqttOutcome.COMPLETED, ack.reason))
                }
        }
    }

    /** [op] is acknowledged: the server no longer holds its place in the quota, if this link gave it one. */
    private fun release(op: PublishOp) {
        if (op.link == linkNumber) unacked--
    }

    /**
     * An acknowledgement for an identifier no operation holds. One this session never used is refused; one that
     * already finished is a late duplicate, refused unless the app tolerates it (then dropped, and told to the observer).
     */
    private fun unmatched(
        type: PacketType,
        id: Int,
    ) {
        if (!m.sends.used.contains(id)) return violate(wire.protocolError, UnknownPacketId(type, id))
        if (!m.rules.tolerated(LateDuplicateAck) { Shown("$type id $id") }) violate(wire.protocolError, LateDuplicateAck)
    }

    private fun released(id: Int) {
        m.places.released(id)
        if (keeping !is Keeping.InStore || keeping.ledger.received.serverLetGo(id)) pubComps.add(id)
    }

    private fun answered(
        type: PacketType,
        ack: ListAckView,
    ) {
        val op = m.sends.opFor(ack.id) ?: return unmatched(type, ack.id)
        if (op !is ListOp || !op.sent) return
        for (code in ack.codes) {
            if (!wire.definedListCode(type, code)) return violate(wire.protocolError, ReservedAckCode(type, code))
        }
        op.codes = ack.codes
        m.sends.finish(op, MqttOutcome.of(MqttOutcome.ANSWERED, 0))
    }

    private fun publish(
        input: Inlet,
        size: Int,
        now: Nanos,
    ) {
        val delivery = wire.publishDelivery(input.bytes)
        val view = wire.inbound(input.bytes)
        // The one walk of the property block: a Subscription Identifier of 0, or one longer than four bytes, closes the link
        // (§3.3.2.3.8, thrown); the identifiers it found go on with the message, for the routing.
        carried.count = wire.subscriptionIds(input.bytes, view, carried.values)
        val topic =
            try {
                val alias = wire.topicAlias(input.bytes)
                // Only a PUBLISH that uses a Topic Alias makes memory (a mapping, once); the rest is the common path.
                if (alias == 0) {
                    InboundTopic.InFrame
                } else {
                    context(m.memory) { aliases.topicOf(input.bytes, input.bytes.position() + view.topicOffset, view.topicLength, alias) }
                }
            } catch (refused: TopicAliasRefused) {
                // Closed for it: the packet is dropped.
                input.bytes.position(input.bytes.position() + size)
                violate(if (refused.violation is InvalidTopicAlias) wire.topicAliasInvalid else wire.protocolError, refused.violation)
                return
            }
        val kept = input.keep(size)
        if (delivery.qos == QoS.AtMostOnce) {
            m.inbound.atMostOnce(kept, topic, carried)
            return
        }
        if (heldCount == 0 && admit(kept, topic, carried, now)) return
        if (wire.pastWindow == PastWindow.Violation) {
            kept.close()
            violate(wire.windowExceeded, ReceiveMaximumExceeded(wire.inboundWindow))
            return
        }
        val bytes = size.toLong()
        if (heldCount == held.size || heldBytes + bytes > m.limits.maxHeldBytes.inWholeBytes) {
            kept.close()
            val which = if (heldCount == held.size) Limit.HeldMessages else Limit.HeldBytes
            m.record(End.Overrun(which, if (which == Limit.HeldMessages) held.size.toLong() else m.limits.maxHeldBytes.inWholeBytes))
            abort()
            return
        }
        held[(heldHead + heldCount) % held.size] = handleOf(kept)
        heldCount++
        heldBytes += bytes
    }

    /** Gives a QoS 1/2 PUBLISH its place, or answers false when the window is full. */
    private fun admit(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        now: Nanos,
    ): Boolean {
        val msg = kept.onlyRun()
        wire.peek(msg, Int.MAX_VALUE) // the header its decode reads
        val delivery = wire.publishDelivery(msg)
        val id = delivery.fold({ 0 }, { packetId, _ -> packetId.value })
        val qos = delivery.qos.level
        if (keeping is Keeping.InStore && keeping.ledger.received.leavesToServer(kept, qos, carries)) {
            // Neither handed over nor acknowledged: the server still has it.
            kept.close()
            return true
        }
        when (m.places.handled[id]) {
            HandledRecord.IN_PROGRESS -> {
                // The server sent it again while it is still being handled. Its acknowledgement is already owed, unless the link the
                // handler started on is gone: then the handler's settle answers this redelivery (see [Orphan]).
                val orphan = m.places.orphan(id)
                val answered = orphan == null || m.places.adopt(orphan, payload(id, qos), now)
                if (answered) kept.close()
                return answered
            }
            HandledRecord.DONE, HandledRecord.ABANDONED -> {
                if (delivery.duplicate) {
                    // Handled before the link died: acknowledge from the record, in order, without running it again.
                    val how = if (m.places.handled[id] == HandledRecord.DONE) Settlement.Done else Settlement.Abandoned
                    return m.places.reserve(payload(id, qos), now, { false }) { seq ->
                        kept.close()
                        m.places.ring.settle(seq, how)
                        true
                    }
                }
                m.places.handled[id] = HandledRecord.NONE
                if (keeping is Keeping.InStore && qos == QoS.ExactlyOnce.level) keeping.ledger.received.namesNewMessage(id)
            }
        }
        return m.places.reserve(payload(id, qos), now, { false }) { seq ->
            m.places.handled[id] = HandledRecord.IN_PROGRESS
            if (keeping is Keeping.InStore) {
                keeping.ledger.received.arrived(seq, id, qos, kept, topic, carries)
            } else {
                m.inbound.ordered(seq, kept, topic, carries, From.Link)
            }
            true
        }
    }

    /** The stream finished [bytes] into a packet that needed [need]: counts only, the partial bytes are dropped. */
    private fun truncated(
        bytes: ReadBuffer,
        need: Int,
    ) {
        m.record(End.Truncated(wire.truncatedKind(bytes), need.toLong(), bytes.remaining().toLong()))
        bytes.position(bytes.limit())
    }

    private fun violate(
        code: C,
        violation: MqttViolation,
    ) {
        m.record(violation)
        when (wire.afterViolation) {
            AfterViolation.SayWhy -> {
                leave(code)
                m.leaving = Leaving.With(word)
            }
            AfterViolation.JustClose -> abort()
        }
    }

    private fun abort() {
        phase = Phase.Aborting
    }

    /** This link has a last word, DISCONNECT with [reason], and nothing more is read ([LastWord]). */
    private fun leave(reason: C) {
        word = LastWord(wire, reason, readAt.after(m.closeWithin))
        phase = Phase.OweDisconnect
    }

    /** This link says DISCONNECT and the next one of the same connect takes its place ([OneConnect]). Nothing else is read from it. */
    private fun replaceLink() {
        m.record(End.WeFinished)
        m.replaceLink()
        leave(wire.normal)
    }

    // ── bytes out ───────────────────────────────────────────────────────────────────────────────────────────────────

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        // Nothing more is written once we finished or abort: the outlet is not even asked for room (rule 3).
        if (phase == Phase.Aborting || phase == Phase.Finished) return next(now)
        val buf = out.buffer()
        when (phase) {
            Phase.OweConnect -> {
                if (buf.remaining() < wire.connectSize(m.atServer.connectStart)) return Next.Idle
                wire.writeConnect(buf, m.atServer.connectStart)
                m.atServer.connecting()
                lastWrite = now.raw
                connAckBy = now.after(m.connAckWithin)
                phase = Phase.AwaitConnAck
            }
            Phase.AwaitConnAck -> Unit
            Phase.Live -> live(buf, out, now)
            Phase.OweDisconnect -> {
                if (word.say(buf, out)) phase = Phase.Finished
            }
            Phase.Aborting, Phase.Finished -> Unit
        }
        return next(now)
    }

    private fun live(
        buf: WriteBuffer,
        out: Outlet,
        now: Nanos,
    ) {
        if (connectOwed) {
            if (buf.remaining() < wire.connectSize(m.atServer.connectStart)) return
            wire.writeConnect(buf, m.atServer.connectStart)
            connectOwed = false
        }
        if (keeping is Keeping.InStore) keeping.ledger.pass(this)
        retire(now)
        if (keeping is Keeping.InStore) keeping.ledger.received.answer(this)
        while (acksCount > 0) {
            val entry = acks[acksHead]
            val reason = entry ushr 18
            if (buf.remaining() < wire.ackSize(reason)) return
            val type = if ((entry ushr 16) and 3 == QoS.AtLeastOnce.level) PacketType.PubAck else PacketType.PubRec
            wire.writeAck(buf, type, entry and 0xFFFF, reason)
            // A PUBACK ends the exchange: the id is free, and a later message under it is new, not a redelivery of this one.
            // A PUBREC keeps its record until PUBREL, unless it said no: that ends the exchange too ([MQTT-4.3.3-9]; 3.1.1 cannot say it).
            if (type == PacketType.PubAck || (reason >= UNSPECIFIED_ERROR && wire.version == ProtocolVersion.V5)) {
                m.places.handled[entry and 0xFFFF] = HandledRecord.NONE
            }
            acksHead = (acksHead + 1) % acks.size
            acksCount--
            lastWrite = now.raw
        }
        while (pubComps.size > 0) {
            if (buf.remaining() < wire.ackSize(0)) return
            val id = pubComps.first()
            wire.writeAck(buf, PacketType.PubComp, id, 0)
            pubComps.remove(id)
            lastWrite = now.raw
        }
        while (resendAt < resend.size) {
            val op = resend[resendAt]
            // Finished since the CONNACK (the server answered it before we sent it again): nothing to send.
            if (m.sends.byId[op.packetId] !== op) {
                resendAt++
                continue
            }
            // Held: not resent, see [PublishOp.Stage]. Queued: this is not the message the list was made for but a later use of its
            // pooled op (answered and given back while this resend waited), which the queue writes as a new message.
            if (op is PublishOp && (op.stage == PublishOp.Stage.Held || op.stage == PublishOp.Stage.Queued)) {
                resendAt++
                continue
            }
            // Its PUBREL waits for the store; if the store stopped, it is never sent.
            if (op is PublishOp && op.recording === Recording.Pending) break
            if (op is PublishOp && op.recording is Recording.Refused) {
                resendAt++
                continue
            }
            if (refused(op)) {
                resendAt++
                continue
            }
            // §4.9.0-2: the link's quota bounds the PUBLISHes of earlier links too, which wait for acknowledgements.
            if (op is PublishOp && op.stage == PublishOp.Stage.Sent) {
                if (unacked >= quota) break
                m.sends.tellRemaining(op, now)
            }
            if (!write(buf, op, redelivery = true)) return
            resendAt++
            lastWrite = now.raw
        }
        // The PUBRELs of this link's PUBRECs go even while a resend waits for quota: they are what frees it.
        while (pubRels.size > 0) {
            if (buf.remaining() < wire.ackSize(0)) return
            val id = pubRels.first()
            wire.writeAck(buf, PacketType.PubRel, id, 0)
            pubRels.remove(id)
            lastWrite = now.raw
        }
        // Operations queued after the resends wait for them (§4.4.0-1: original order), the keep alive does not.
        val resending = resendAt < resend.size
        while (!resending && m.sends.queued > 0) {
            val op = m.sends.peekQueued()
            if (op is DisconnectOp) {
                if (!word.say(buf, out)) return
                phase = Phase.Finished
                m.sends.dequeue()
                m.atServer.saidGoodbye()
                m.record(End.WeFinished)
                m.sends.finish(op, MqttOutcome.of(MqttOutcome.WRITTEN, 0))
                return
            }
            if (op is ListOp && op.standing(brokerFor(op)) === Standing.Unwanted) {
                m.sends.dequeue()
                m.sends.finish(op, MqttOutcome.of(MqttOutcome.WITHDRAWN, 0))
                continue
            }
            if (op is PublishOp && op.stage == PublishOp.Stage.Queued && op.isTakenBack()) {
                m.sends.dequeue()
                m.sends.unsent(op, MqttOutcome.of(MqttOutcome.NOT_SENT_TAKEN_BACK, 0))
                continue
            }
            if (refused(op)) {
                m.sends.dequeue()
                continue
            }
            // Its record first: a restarted session must know every packet identifier the server may hold. What is behind it keeps its order.
            if (op.recording === Recording.Pending) break
            if (keeping is Keeping.InStore && op is PublishOp && op.leaves == Leaves.Later) {
                // All that wait with it, in one commit; one that the store could not note is finished, and out of the queue.
                keeping.ledger.leaving(m.sends.queuedPublishes())
                if (op.leaves == Leaves.Later) break
                continue
            }
            if (op is PublishOp && op.qos != QoS.AtMostOnce && unacked >= quota) break
            if (op is PublishOp && op.stage == PublishOp.Stage.Queued) {
                if (buf.remaining() < op.body.size) return
                // The claim is the last step before the write: until then the caller can still take the message back.
                if (!m.sends.claimed(op, now)) {
                    m.sends.dequeue()
                    continue
                }
                m.sends.tellRemaining(op, now)
            }
            if (!write(buf, op, redelivery = false)) return
            m.sends.dequeue()
            lastWrite = now.raw
        }
        if (keepAlive > 0 && !pingOutstanding && (pingOwed || now.raw - lastWrite >= keepAlive)) {
            if (buf.remaining() < PING_BYTES) return
            wire.writePingRequest(buf)
            pingOwed = false
            pingOutstanding = true
            pingAnswerBy = now.raw + keepAlive
            lastWrite = now.raw
        }
    }

    /**
     * Whether [op] is over what this link's server limits us to (§3.2.2.3: Maximum QoS, Retain Available, Topic Alias
     * Maximum, Maximum Packet Size, Wildcard and Shared Subscription Available). If so it is finished with the limit it is
     * over and nothing is written for it. Never changes the call: a QoS is not lowered nor a retain flag dropped. A PUBREL
     * is not a PUBLISH and no limit applies to it. A PUBLISH written on an earlier link (a resend) says so.
     */
    private fun refused(op: MqttOp): Boolean {
        val over =
            when (op) {
                is PublishOp -> if (op.stage == PublishOp.Stage.Released) OverLimit.None else limits.overForPublish(op.qos, op.body)
                is ListOp -> limits.overForList(op.body)
                is DisconnectOp -> OverLimit.None
            }
        if (over == OverLimit.None) return false
        val resend = op is PublishOp && op.stage == PublishOp.Stage.Sent
        val kind = if (resend) MqttOutcome.RESEND_OVER_LIMIT else MqttOutcome.OVER_LIMIT
        val outcome = MqttOutcome.over(kind, over, limits.valueOf(over))
        if (resend && op is PublishOp && op.qos == QoS.ExactlyOnce) {
            // The broker may hold this identifier (it may have the message, PUBREC lost): the op is told but keeps it, so no later
            // message is numbered with it. A CONNACK without Session Present, which clears what the broker holds, finishes it.
            op.stage = PublishOp.Stage.Held
            m.session.reach(op.seq, outcome.outcome())
            return true
        }
        if (op is PublishOp && op.stage == PublishOp.Stage.Queued) m.sends.unsent(op, outcome) else m.sends.finish(op, outcome)
        return true
    }

    /** Writes [op]'s packet if it fits. A first write marks it sent; a redelivery of a released QoS 2 is its PUBREL. */
    private fun write(
        buf: WriteBuffer,
        op: MqttOp,
        redelivery: Boolean,
    ): Boolean {
        when (op) {
            is PublishOp -> {
                if (op.stage == PublishOp.Stage.Released) {
                    if (buf.remaining() < wire.ackSize(0)) return false
                    wire.writeAck(buf, PacketType.PubRel, op.packetId, 0)
                    pubRels.remove(op.packetId) // a PUBREC read before this resend already owed it: once is enough
                    take(op)
                    return true
                }
                if (buf.remaining() < op.body.size) return false
                op.body.write(buf, op.delivery(redelivery))
                if (op.qos == QoS.AtMostOnce) {
                    m.sends.finish(op, MqttOutcome.of(MqttOutcome.WRITTEN, 0))
                } else {
                    take(op)
                    if (op.stage == PublishOp.Stage.Queued) {
                        op.stage = PublishOp.Stage.Sent
                        op.sentAt = m.sends.stamp()
                        m.session.reach(op.seq, MqttOutcome.of(MqttOutcome.WRITTEN, 0).outcome())
                    }
                }
            }
            is ListOp -> {
                if (buf.remaining() < op.body.size) return false
                op.body.write(buf, op.packetId)
                if (!op.sent) {
                    op.sent = true
                    op.sentAt = m.sends.stamp()
                }
            }
            is DisconnectOp -> throw IllegalStateException()
        }
        return true
    }

    /** [op] holds one of this link's quota now: it was written here. */
    private fun take(op: PublishOp) {
        op.link = linkNumber
        unacked++
    }

    /** Moves the settled run at the ring's head to the acknowledgements owed, then admits held messages. */
    private fun retire(now: Nanos) {
        if (keeping !is Keeping.InStore || keeping.ledger.received.canRetire()) {
            m.places.ring.retire { payload, how ->
                val id = (payload and 0xFFFF).toInt()
                val abandoned = how == Settlement.Abandoned
                if (keeping is Keeping.InStore) keeping.ledger.received.retired(m.places.headSeq)
                m.places.retired(id, how)
                val reason = if (abandoned) UNSPECIFIED_ERROR else 0
                if (keeping is Keeping.InStore && payload.toInt() ushr 16 == QoS.ExactlyOnce.level) {
                    keeping.ledger.received.received(id, reason)
                } else {
                    owe(payload.toInt(), reason)
                }
            }
        }
        if (keeping is Keeping.InStore) keeping.ledger.received.relieve()
        while (heldCount > 0) {
            val kept = byteSegmentsOf(held[heldHead])
            val size = kept.size.inWholeBytes
            if (!admit(kept, InboundTopic.InFrame, CarriedIds.NONE, now)) break
            held[heldHead] = 0L
            heldHead = (heldHead + 1) % held.size
            heldCount--
            heldBytes -= size
        }
        m.places.publishLag(now)
    }

    /** An acknowledgement of the message [payload] names (identifier, then QoS from bit 16) is owed. */
    private fun owe(
        payload: Int,
        reason: Int,
    ) {
        acks[(acksHead + acksCount) % acks.size] = payload or (reason shl 18)
        acksCount++
    }

    override fun receivedBy(
        id: Int,
        reason: Int,
    ) = owe(payload(id, QoS.ExactlyOnce.level), reason)

    override fun complete(id: Int) = pubComps.add(id)

    override fun release(id: Int) = pubRels.add(id)

    private fun next(now: Nanos): Next =
        when (phase) {
            Phase.Aborting -> Next.abort(abortWith)
            Phase.OweDisconnect, Phase.Finished -> word.next(now)
            Phase.AwaitConnAck ->
                if (now.raw >= connAckBy) {
                    m.record(End.Lost(LossKind.HandshakeUnanswered)) // the broker never answered CONNECT
                    Next.abort(abortWith)
                } else {
                    Next.wakeAt(Nanos(connAckBy))
                }
            Phase.Live ->
                when {
                    keepAlive == 0L -> Next.Idle
                    pingOutstanding && now.raw >= pingAnswerBy -> {
                        m.record(End.Lost(LossKind.KeepAliveUnanswered))
                        phase = Phase.Aborting
                        Next.abort(abortWith)
                    }
                    pingOutstanding -> Next.wakeAt(Nanos(pingAnswerBy))
                    else -> Next.wakeAt(Nanos(lastWrite + keepAlive))
                }
            else -> Next.Idle
        }

    override fun probe(now: Nanos) {
        pingOwed = true
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        phase = Phase.Finished
        m.linkEnded()
        m.linkLimits(LinkLimits.None)
        aliases.release()
        m.inbound.linkEnded()
        m.sends.dropQueuedAtMostOnce()
        m.sends.unlinked()
        if (keeping is Keeping.InStore) keeping.ledger.received.linkEnding()
        m.places.dropPlaces { id, qos, was -> m.places.dropped(id, qos, was) }
        if (keeping is Keeping.InStore) keeping.ledger.received.linkEnded()
        while (heldCount > 0) {
            byteSegmentsOf(held[heldHead]).close()
            held[heldHead] = 0L
            heldHead = (heldHead + 1) % held.size
            heldCount--
        }
        heldBytes = 0
        m.places.publishLag(now)
    }

    private enum class Phase {
        OweConnect,
        AwaitConnAck,
        Live,
        OweDisconnect,
        Aborting,
        Finished,
        ;

        val isEnding: Boolean get() = this == OweDisconnect || this == Aborting || this == Finished
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val PING_BYTES = 2
        const val UNSPECIFIED_ERROR = 0x80
    }
}

private fun payload(
    id: Int,
    qos: Int,
): Int = id or (qos shl 16)
