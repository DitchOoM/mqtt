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

/** What the link does when the server went too far. */
internal interface Breaks<C> {
    fun violate(
        code: C,
        violation: MqttViolation,
    )

    fun abort()
}

/**
 * What one link receives and acknowledges: PUBLISHes get their places, in arrival order, and their acknowledgements leave in that order.
 * What outlives the link is in [m].
 */
internal class LinkInbox<C>(
    private val m: MqttMachines<C>,
    private val breaks: Breaks<C>,
) {
    private val keeping = m.keeping
    private val wire = m.wire
    private val carried = CarriedIds(CarriedIds.MAX)

    // Acknowledgements owed for retired inbound places, in order: id | qos << 16 | reason << 18.
    private val acks = IntArray(wire.inboundWindow)

    // The server's Topic Alias mappings; per link, so none carries over to the next connection.
    private val aliases = InboundAliases(wire.topicAliasMaximum)
    private var acksHead = 0
    private var acksCount = 0
    private val pubComps = IdSet()

    // 3.1.1: messages past the window wait here, in arrival order, within the held-messages and held-bytes bounds.
    // Raw handles of the held packets: an array of the value class would box each one.
    private val held =
        LongArray(if (wire.pastWindow == PastWindow.Held) m.limits.maxHeldMessages else 0)
    private var heldHead = 0
    private var heldCount = 0
    private var heldBytes = 0L

    fun publish(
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
                breaks.violate(
                    if (refused.violation is InvalidTopicAlias) wire.topicAliasInvalid else wire.protocolError,
                    refused.violation,
                )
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
            breaks.violate(wire.windowExceeded, ReceiveMaximumExceeded(wire.inboundWindow))
            return
        }
        val bytes = size.toLong()
        if (heldCount == held.size || heldBytes + bytes > m.limits.maxHeldBytes.inWholeBytes) {
            kept.close()
            val which = if (heldCount == held.size) Limit.HeldMessages else Limit.HeldBytes
            m.record(End.Overrun(which, if (which == Limit.HeldMessages) held.size.toLong() else m.limits.maxHeldBytes.inWholeBytes))
            breaks.abort()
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

    /** Writes the acknowledgements owed, telling each to [wrote]; false when there is no room for the next. */
    inline fun write(
        buf: WriteBuffer,
        wrote: () -> Unit,
    ): Boolean {
        while (acksCount > 0) {
            val entry = acks[acksHead]
            val reason = entry ushr 18
            if (buf.remaining() < wire.ackSize(reason)) return false
            val type = if ((entry ushr 16) and 3 == QoS.AtLeastOnce.level) PacketType.PubAck else PacketType.PubRec
            wire.writeAck(buf, type, entry and 0xFFFF, reason)
            // A PUBACK ends the exchange: the id is free, and a later message under it is new, not a redelivery of this one.
            // A PUBREC keeps its record until PUBREL, unless it said no: that ends the exchange too ([MQTT-4.3.3-9]; 3.1.1 cannot say it).
            if (type == PacketType.PubAck || (reason >= UNSPECIFIED_ERROR && wire.version == ProtocolVersion.V5)) {
                m.places.handled[entry and 0xFFFF] = HandledRecord.NONE
            }
            acksHead = (acksHead + 1) % acks.size
            acksCount--
            wrote()
        }
        while (pubComps.size > 0) {
            if (buf.remaining() < wire.ackSize(0)) return false
            val id = pubComps.first()
            wire.writeAck(buf, PacketType.PubComp, id, 0)
            pubComps.remove(id)
            wrote()
        }
        return true
    }

    /** Moves the settled run at the ring's head to the acknowledgements owed, then admits held messages. */
    fun retire(now: Nanos) {
        if (keeping !is Keeping.InStore || keeping.ledger.received.canRetire()) retireSettled()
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

    /**
     * As many as there is room for: a server that does not read gets no more messages handled than it can be told of, and the window
     * stays full until it reads again.
     */
    private fun retireSettled() {
        m.places.ring.retire { payload, how ->
            if (!hasRoom) return
            val id = (payload and 0xFFFF).toInt()
            val abandoned = how == Settlement.Abandoned
            m.places.retired(id, how)
            val reason = if (abandoned) UNSPECIFIED_ERROR else 0
            if (keeping is Keeping.InStore && payload.toInt() ushr 16 == QoS.ExactlyOnce.level) {
                keeping.ledger.received.received(id, reason)
            } else {
                owe(payload.toInt(), reason)
            }
        }
    }

    /** Whether one more acknowledgement can be owed. */
    val hasRoom: Boolean get() = acksCount < acks.size

    /** An acknowledgement of the message [payload] names (identifier, then QoS from bit 16) is owed. */
    private fun owe(
        payload: Int,
        reason: Int,
    ) {
        acks[(acksHead + acksCount) % acks.size] = payload or (reason shl 18)
        acksCount++
    }

    fun receivedBy(
        id: Int,
        reason: Int,
    ) = owe(payload(id, QoS.ExactlyOnce.level), reason)

    /** PUBCOMP for [id] is owed. */
    fun complete(id: Int) = pubComps.add(id)

    fun dropAliases() = aliases.release()

    /** The link ended: the server sends what was held again. */
    fun dropHeld() {
        while (heldCount > 0) {
            byteSegmentsOf(held[heldHead]).close()
            held[heldHead] = 0L
            heldHead = (heldHead + 1) % held.size
            heldCount--
        }
        heldBytes = 0
    }

    companion object {
        const val UNSPECIFIED_ERROR = 0x80
    }
}

private fun payload(
    id: Int,
    qos: Int,
): Int = id or (qos shl 16)
