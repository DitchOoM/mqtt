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
 * What one link sends of the session's operations, within its server's limits and quota, and the server's answers to them. Which
 * operation is next is the machine's to say; what outlives the link is in [m].
 */
internal class LinkOutbox<C>(
    private val m: MqttMachines<C>,
    private val breaks: Breaks<C>,
) {
    private val keeping = m.keeping
    private val wire = m.wire

    // The server's Receive Maximum and how many of our QoS 1/2 PUBLISHes written on THIS link it holds (§4.9: a link's own
    // send quota; one resumed from an earlier link starts full again and is spent by the resends).
    private var quota = 0xFFFF
    private var unacked = 0
    private val linkNumber = m.nextLink()

    // What the server of this link limits us to (its CONNACK); none until it is read.
    private var limits = LinkLimits.None

    private val pubRels = IdQueue()

    /** What this link owes before it writes its first QoS 2 PUBLISH: PUBREL for every identifier, when the session was taken over from a lost half. */
    internal sealed interface Releasing {
        object No : Releasing

        /** Owed for [slots] identifiers, not begun: nothing else waits for it, but a QoS 2 PUBLISH. */
        class Owed(
            val slots: Int,
        ) : Releasing

        /** Begun: PUBREL is written (the rest as room allows) and PUBCOMP for each is awaited. */
        class Yes(
            val ids: IdRelease,
        ) : Releasing
    }

    internal var releasing: Releasing = Releasing.No
        private set

    /** The link took over a session this client holds nothing of: no QoS 2 PUBLISH goes out before PUBREL for each of [slots] identifiers is answered. */
    fun owesRelease(slots: Int) {
        releasing = Releasing.Owed(slots)
    }

    /** Whether a QoS 2 PUBLISH must wait for the release. */
    val mustRelease: Boolean get() = releasing !is Releasing.No

    /** Whether PUBREL of an identifier is written or unanswered: the answer is awaited. */
    val isReleasing: Boolean get() = releasing is Releasing.Yes

    /** Begins an owed release; true if it began now. */
    fun beginRelease(): Boolean {
        return when (val r = releasing) {
            Releasing.No, is Releasing.Yes -> false
            is Releasing.Owed -> {
                releasing = Releasing.Yes(IdRelease(r.slots))
                true
            }
        }
    }

    /** Writes the PUBRELs of the release not yet written, telling [wrote] if any; false when there is no room for the next. */
    inline fun writeReleases(
        buf: WriteBuffer,
        wrote: () -> Unit,
    ): Boolean =
        when (val r = releasing) {
            Releasing.No, is Releasing.Owed -> true
            is Releasing.Yes -> {
                val before = r.ids.written
                val room = r.ids.write(buf, wire)
                if (r.ids.written != before) wrote()
                room
            }
        }

    /** The link is accepted: its server takes [receiveMaximum] unacknowledged PUBLISHes, and what its CONNACK said else. */
    fun opened(receiveMaximum: Int) {
        quota = receiveMaximum
        unacked = 0
        limits = wire.serverLimits
    }

    /** Whether the server holds as many QoS 1/2 PUBLISHes of this link as it takes. */
    val isFull: Boolean get() = unacked >= quota

    /** PUBREL for [id] is owed. */
    fun release(id: Int) = pubRels.add(id)

    fun acknowledged(
        type: PacketType,
        ack: AckView,
    ) {
        if (type == PacketType.PubComp && released(ack.id)) return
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
                        if (keeping is Keeping.InStore) keeping.ledger.serverHas(op) else pubRels.add(ack.id)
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

    /** Whether PUBCOMP for [id] answered a PUBREL of the release; the last one ends it. */
    private fun released(id: Int): Boolean =
        when (val r = releasing) {
            Releasing.No, is Releasing.Owed -> false
            is Releasing.Yes -> {
                val answered = r.ids.answered(id)
                if (answered && r.ids.isDone) {
                    releasing = Releasing.No
                    m.atServer.released()
                    m.inbound.identifiersReleased(r.ids.slots)
                }
                answered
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
        if (!m.sends.used.contains(id)) return breaks.violate(wire.protocolError, UnknownPacketId(type, id))
        if (!m.rules.tolerated(LateDuplicateAck) { Shown("$type id $id") }) breaks.violate(wire.protocolError, LateDuplicateAck)
    }

    fun answered(
        type: PacketType,
        ack: ListAckView,
    ) {
        val op = m.sends.opFor(ack.id) ?: return unmatched(type, ack.id)
        if (op !is ListOp || !op.sent) return
        for (code in ack.codes) {
            if (!wire.definedListCode(type, code)) return breaks.violate(wire.protocolError, ReservedAckCode(type, code))
        }
        op.codes = ack.codes
        m.sends.finish(op, MqttOutcome.of(MqttOutcome.ANSWERED, 0))
    }

    /** Writes the PUBRELs owed, telling each to [wrote]; false when there is no room for the next. */
    inline fun writePubRels(
        buf: WriteBuffer,
        wrote: () -> Unit,
    ): Boolean {
        while (pubRels.size > 0) {
            if (buf.remaining() < wire.ackSize(0)) return false
            val id = pubRels.first()
            wire.writeAck(buf, PacketType.PubRel, id, 0)
            pubRels.remove(id)
            wrote()
        }
        return true
    }

    /**
     * Whether [op] is over what this link's server limits us to (§3.2.2.3: Maximum QoS, Retain Available, Topic Alias
     * Maximum, Maximum Packet Size, Wildcard and Shared Subscription Available). If so it is finished with the limit it is
     * over and nothing is written for it. Never changes the call: a QoS is not lowered nor a retain flag dropped. A PUBREL
     * is not a PUBLISH and no limit applies to it. A PUBLISH written on an earlier link (a resend) says so.
     */
    fun refused(op: MqttOp): Boolean {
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
    fun write(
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
}
