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
    StoreAnswers,
    Breaks<C> {
    private val keeping = m.keeping
    private val wire = m.wire
    private val maxPacketBytes =
        m.limits.maxMessageBytes.inWholeBytes
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private val inbox = LinkInbox(m, this)
    private val outbox = LinkOutbox(m, this)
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

    // When the PUBCOMPs of the release must be in, while the link owes it (a server that answers none is a handshake unanswered).
    private var releaseBy = Long.MAX_VALUE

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

    // When DISCONNECT leaves at the latest, while it waits for handlers ([waitsForHandlers]).
    private var disconnectBy = Long.MAX_VALUE

    private var resend: List<MqttOp> = emptyList()
    private var resendAt = 0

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
        // Finished at a packet boundary. To MQTT a close without DISCONNECT is a lost link, and a link that only we can still write to
        // serves nobody: our stream finishes too (next flush), the link ends, and the session dials again. Waiting would leave the client "live"
        // on a half-closed connection for ever, since nothing more is read from it.
        if (mark == Mark.Finished && !phase.isEnding) {
            phase = Phase.PeerFinished
            return LastWord.DoneReading
        }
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
            type == PacketType.Publish -> return inbox.publish(input, size, now)
            type == PacketType.PubAck || type == PacketType.PubRec || type == PacketType.PubComp ->
                outbox.acknowledged(
                    type,
                    wire.ack(bytes),
                )
            type == PacketType.PubRel -> released(wire.ack(bytes).id)
            type == PacketType.SubAck || type == PacketType.UnsubAck -> outbox.answered(type, wire.listAck(bytes))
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
                    // A link before this one ended with the release unanswered: it is owed again.
                    m.atServer.release is SessionAtServer.Release.Owed -> StaleSession.Released
                    m.atServer.accepted == SessionAtServer.Accepted.Never -> wire.staleSession
                    else -> StaleSession.TakenOver
                }
            when (present) {
                StaleSession.TakenOver -> Unit
                StaleSession.Released -> {
                    m.atServer.owesRelease()
                }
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
        // A session that is not there has no identifiers to release.
        if (!ack.sessionPresent) m.atServer.released()
        val wipedStale = m.atServer.connectStart == SessionStart.Clean && wire.staleSession == StaleSession.Wiped
        m.atServer.accept()
        // The clean link that wiped the stale session ends with its connection: it is replaced at once by the one that keeps it.
        if (wipedStale) return replaceLink()
        connectOwed = phase == Phase.OweConnect
        phase = Phase.Live
        keepAlive = ack.keepAlive(wire.keepAliveSeconds) * NANOS_PER_SECOND
        lastWrite = now.raw
        outbox.opened(ack.receiveMaximum)
        if (m.atServer.release is SessionAtServer.Release.Owed) outbox.owesRelease(m.session.slots)
        broker = if (ack.sessionPresent) SessionAtBroker.Kept else SessionAtBroker.Lost
        acceptedAt = m.sends.stamp()
        m.linkLimits(wire.serverLimits)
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

    private fun released(id: Int) {
        m.places.released(id)
        if (keeping !is Keeping.InStore || keeping.ledger.received.serverLetGo(id)) inbox.complete(id)
    }

    /** The stream finished [bytes] into a packet that needed [need]: counts only, the partial bytes are dropped. */
    private fun truncated(
        bytes: ReadBuffer,
        need: Int,
    ) {
        m.record(End.Truncated(wire.truncatedKind(bytes), need.toLong(), bytes.remaining().toLong()))
        bytes.position(bytes.limit())
    }

    override fun violate(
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

    override fun abort() {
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
        if (phase == Phase.PeerFinished) {
            out.cut(Mark.Finished)
            phase = Phase.Finished
        }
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
            Phase.Aborting, Phase.Finished, Phase.PeerFinished -> Unit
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
        // Read first: what the handlers that are done settled is acknowledged in this pass then.
        val isQuiet = m.handlers.isQuiet
        if (keeping is Keeping.InStore) keeping.ledger.pass(this)
        do {
            inbox.retire(now)
            if (keeping is Keeping.InStore) keeping.ledger.received.answer(this)
            // What found no room among those owed has it once they are written.
            val isMoreDue = !inbox.hasRoom
            if (!inbox.write(buf) { lastWrite = now.raw }) return
        } while (isMoreDue)
        // The release of a session taken over from a lost half goes on while anything else is written.
        if (!outbox.writeReleases(buf) { lastWrite = now.raw }) return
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
            // Its PUBREL waits for the store.
            if (op is PublishOp && op.recording === Recording.Pending) break
            if (outbox.refused(op)) {
                resendAt++
                continue
            }
            // §4.9.0-2: the link's quota bounds the PUBLISHes of earlier links too, which wait for acknowledgements.
            if (op is PublishOp && op.stage == PublishOp.Stage.Sent) {
                if (outbox.isFull) break
                m.sends.tellRemaining(op, now)
            }
            if (!outbox.write(buf, op, redelivery = true)) return
            resendAt++
            lastWrite = now.raw
        }
        // The PUBRELs of this link's PUBRECs go even while a resend waits for quota: they are what frees it.
        if (!outbox.writePubRels(buf) { lastWrite = now.raw }) return
        // Operations queued after the resends wait for them (§4.4.0-1: original order), the keep alive does not.
        val resending = resendAt < resend.size
        while (!resending && m.sends.queued > 0) {
            val op = m.sends.peekQueued()
            if (op is DisconnectOp) {
                if (waitsForHandlers(isQuiet, now)) break
                if (!(if (op.session == SessionWord.Ends) word.endingTheSession() else word).say(buf, out)) return
                phase = Phase.Finished
                m.sends.dequeue()
                m.atServer.saidGoodbye(op.session)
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
            if (outbox.refused(op)) {
                m.sends.dequeue()
                continue
            }
            // The first QoS 2 PUBLISH of a session taken over from a lost half begins the release, and waits for it; what is queued behind it
            // waits too, so that the order of the queue is the order on the wire. QoS 0 and 1 before it, and every acknowledgement, go on.
            if (op is PublishOp && op.qos == QoS.ExactlyOnce && op.stage == PublishOp.Stage.Queued && outbox.mustRelease) {
                // A close does not wait for the release: the QoS 2 publishes that wait for it end as not sent, and DISCONNECT goes.
                if (m.sends.disconnectQueued()) {
                    m.sends.releaseFailed()
                    continue
                }
                if (outbox.beginRelease()) releaseBy = now.after(m.connAckWithin)
                if (!outbox.writeReleases(buf) { lastWrite = now.raw }) return
                break
            }
            // Its record first: a restarted session must know every packet identifier the server may hold. What is behind it keeps its order.
            if (op.recording === Recording.Pending) break
            if (keeping is Keeping.InStore && op is PublishOp && op.leaves == Leaves.Later) {
                // All that wait with it, in one commit; one that the store could not note is finished, and out of the queue.
                keeping.ledger.leaving(m.sends.queuedPublishes())
                if (op.leaves == Leaves.Later) break
                continue
            }
            if (op is PublishOp && op.qos != QoS.AtMostOnce && outbox.isFull) break
            if (op is PublishOp && op.stage == PublishOp.Stage.Queued) {
                if (buf.remaining() < op.body.size) return
                // The claim is the last step before the write: until then the caller can still take the message back.
                if (!m.sends.claimed(op, now)) {
                    m.sends.dequeue()
                    continue
                }
                m.sends.tellRemaining(op, now)
            }
            if (!outbox.write(buf, op, redelivery = false)) return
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
     * Whether DISCONNECT waits: a handler began and is not done, or its PUBREC waits for the store. Without it the server would send the
     * message again, and at QoS 2 the next run would not know that it was handled. Never longer than [Handlers.disconnectBy].
     */
    private fun waitsForHandlers(
        isQuiet: Boolean,
        now: Nanos,
    ): Boolean {
        val by = m.handlers.disconnectBy.raw
        // Open handlers: the session ends for good, and no later run asks what was handled.
        val waits = keeping is Keeping.InStore && m.handlers.isClosed && now.raw < by && (!isQuiet || keeping.ledger.received.owesPubRec)
        disconnectBy = if (waits) by else Long.MAX_VALUE
        return waits
    }

    override val hasRoom: Boolean get() = inbox.hasRoom

    override fun receivedBy(
        id: Int,
        reason: Int,
    ) = inbox.receivedBy(id, reason)

    override fun complete(id: Int) = inbox.complete(id)

    override fun release(id: Int) = outbox.release(id)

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
            Phase.Live -> wakeOfLive(now)
            else -> Next.Idle
        }

    /** Of a link that is Live: the keep alive's wake, and at the latest when DISCONNECT leaves and when the release must be answered. */
    private fun wakeOfLive(now: Nanos): Next {
        var next = live(now)
        if (disconnectBy != Long.MAX_VALUE) next = sooner(next, disconnectBy)
        if (outbox.isReleasing) next = sooner(next, releaseBy)
        return next
    }

    /** [next], and a wake at [by] at the latest. */
    private fun sooner(
        next: Next,
        by: Long,
    ): Next = next.fold({ Next.wakeAt(Nanos(by)) }, { Next.wakeAt(Nanos(minOf(it.raw, by))) }, { next }, { next })

    /** Of a link that is Live: what the keep alive waits for. */
    private fun live(now: Nanos): Next =
        when {
            outbox.isReleasing && now.raw >= releaseBy -> {
                m.record(End.Lost(LossKind.HandshakeUnanswered)) // the broker never answered PUBREL of the session it said it holds
                phase = Phase.Aborting
                Next.abort(abortWith)
            }
            keepAlive == 0L -> Next.Idle
            pingOutstanding && now.raw >= pingAnswerBy -> {
                m.record(End.Lost(LossKind.KeepAliveUnanswered))
                phase = Phase.Aborting
                Next.abort(abortWith)
            }
            pingOutstanding -> Next.wakeAt(Nanos(pingAnswerBy))
            else -> Next.wakeAt(Nanos(lastWrite + keepAlive))
        }

    override fun probe(now: Nanos) {
        pingOwed = true
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        phase = Phase.Finished
        // Our own DISCONNECT ends it as well: only a link the server or the network ended is a try that failed.
        if (outbox.isReleasing && m.atServer.goodbye == SessionAtServer.Goodbye.NotSaid) {
            when (m.atServer.releaseInterrupted()) {
                SessionAtServer.Tried.Again -> Unit
                SessionAtServer.Tried.GaveUp -> {
                    m.sends.releaseFailed()
                    m.inbound.releaseNotAnswered(m.atServer.releaseTries)
                }
            }
        }
        m.linkEnded()
        m.linkLimits(LinkLimits.None)
        inbox.dropAliases()
        m.inbound.linkEnded()
        m.sends.dropQueuedAtMostOnce()
        m.sends.unlinked()
        if (keeping is Keeping.InStore) keeping.ledger.received.linkEnding()
        m.places.dropPlaces { id, qos, was -> m.places.dropped(id, qos, was) }
        if (keeping is Keeping.InStore) keeping.ledger.linkEnded()
        inbox.dropHeld()
        m.places.publishLag(now)
    }

    private enum class Phase {
        OweConnect,
        AwaitConnAck,
        Live,
        OweDisconnect,
        Aborting,

        /** The peer finished its stream: ours finishes at the next flush. */
        PeerFinished,
        Finished,
        ;

        val isEnding: Boolean get() = this == OweDisconnect || this == Aborting || this == PeerFinished || this == Finished
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val PING_BYTES = 2
        const val UNSPECIFIED_ERROR = 0x80
    }
}
