package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Seq
import kotlin.jvm.JvmInline

/**
 * How an MQTT operation got on: a milestone (Written, Acked, Received, Completed) or how it failed (Refused with the
 * server's reason, SessionDiscarded). Bits 0-7 the reason, 8-15 the kind. Encodes [OpResult].
 */
@JvmInline
internal value class MqttOutcome(
    val raw: Long,
) {
    val kind: Int get() = ((raw ushr 8) and 0xFF).toInt()
    val reason: Int get() = (raw and 0xFF).toInt()

    /** Whether the call was refused for the link's server limits ([OVER_LIMIT], [RESEND_OVER_LIMIT]): nothing was written. */
    val refusedByLimits: Boolean get() = kind == OVER_LIMIT || kind == RESEND_OVER_LIMIT

    /** For [OVER_LIMIT] and [RESEND_OVER_LIMIT]: the limit it was over. */
    val over: OverLimit get() = OverLimit.ofOrdinal(reason)

    /** For [OVER_LIMIT] and [RESEND_OVER_LIMIT]: the number the server limited it to. */
    val limit: Long get() = raw ushr OVER_LIMIT_VALUE_SHIFT

    fun outcome(): OpResult = OpResult(raw)

    override fun toString(): String = "MqttOutcome(${NAMES[kind]}, 0x${reason.toString(16)})"

    companion object {
        const val WRITTEN = 1
        const val ACKED = 2
        const val RECEIVED = 3
        const val COMPLETED = 4
        const val ANSWERED = 5
        const val REFUSED = 6
        const val SESSION_DISCARDED = 7

        /** A SUBSCRIBE or UNSUBSCRIBE nobody wants any more, settled by the lane without being (re)written: nothing for the broker to answer. */
        const val WITHDRAWN = 10

        /** Never written: the link's server limits [OverLimit] (reason), to [OVER_LIMIT_VALUE_SHIFT]: the number it limits to. */
        const val OVER_LIMIT = 8

        /** As [OVER_LIMIT], but the message was written on an earlier link: its resend is what the new link's limits refuse. */
        const val RESEND_OVER_LIMIT = 9
        const val OVER_LIMIT_VALUE_SHIFT = 16
        private val NAMES =
            arrayOf(
                "?",
                "Written",
                "Acked",
                "Received",
                "Completed",
                "Answered",
                "Refused",
                "SessionDiscarded",
                "OverLimit",
                "ResendOverLimit",
                "Withdrawn",
            )

        fun of(
            kind: Int,
            reason: Int,
        ): MqttOutcome = MqttOutcome((kind.toLong() shl 8) or reason.toLong())

        fun of(outcome: OpResult): MqttOutcome = MqttOutcome(outcome.raw)

        /** [kind] ([OVER_LIMIT] or [RESEND_OVER_LIMIT]): the call is over [over], which the server limited to [limit]. */
        fun over(
            kind: Int,
            over: OverLimit,
            limit: Long,
        ): MqttOutcome = MqttOutcome((limit shl OVER_LIMIT_VALUE_SHIFT) or (kind.toLong() shl 8) or over.ordinal.toLong())
    }
}

/**
 * One caller operation on the session. The caller reserves a place for it ([com.ditchoom.sansio.Session.reserve]),
 * learns its packet identifier from [placed] (before anything is stored or sent: persist, then submit), and submits.
 * On the lane, [run] hands it to the machine; the machine settles it. Subclasses resume their waiter in `settled` /
 * `ended` and may follow milestones in [milestone].
 */
internal sealed class MqttOp(
    internal val machines: MqttMachines<*>,
) : Op() {
    private var place: Long = 0

    /** Order of the first write, for resending in the order sent. */
    internal var sentAt: Long = 0

    /** When the lane took this op in (its [run]), on the same count as [sentAt]: told apart from a link's CONNACK by it. */
    internal var ranAt: Long = 0

    /** The link whose send quota this holds: the one it was last written on. */
    internal var link: Int = 0

    internal val seq: Seq get() = Seq(place)

    /** The packet identifier this place carries: the session's slot for it, plus one. */
    internal var packetId: Int = 0
        private set

    /** Records the place [session]'s `reserve` gave; answers its packet identifier. */
    fun placed(
        session: com.ditchoom.sansio.Session,
        seq: Seq,
    ): PacketId {
        place = seq.raw
        packetId = session.slot(seq) + 1
        return PacketId.of(packetId)
    }

    final override fun run(now: Nanos) {
        machines.ran(this)
        ran()
    }

    /** On the lane, once [run] handed this op to the machine. Does nothing unless overridden. */
    open fun ran() = Unit

    /** A milestone short of settling (QoS 2's PUBREC), told through the session so an abandoned op is not. On the lane. */
    open fun milestone(outcome: MqttOutcome) = Unit

    final override fun reached(milestone: OpResult) = milestone(MqttOutcome.of(milestone))

    /** What a recording keeps of the call: its kind, and a PUBLISH's QoS. The payload and topic are the caller's, lent only for the call. */
    final override fun save(into: CallBuilder) {
        when (this) {
            is PublishOp -> {
                val _ = into.kind("publish").number(qos.ordinal.toLong())
            }
            is ListOp -> {
                val _ = into.kind(if (body.type == PacketType.Subscribe) "subscribe" else "unsubscribe")
            }
            is DisconnectOp -> {
                val _ = into.kind("disconnect")
            }
        }
    }
}

/** A PUBLISH. QoS 0 settles once written; QoS 1 at PUBACK; QoS 2 at PUBCOMP, reaching Received at PUBREC. */
internal abstract class PublishOp(
    machines: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
) : MqttOp(machines) {
    /** What this op writes; a pooled op is given a new one (or the same, reset) for each use, before it is reserved. */
    internal var body: PublishBody = body
        private set
    internal var qos: QoS = qos
        private set
    internal var stage: Stage = Stage.Queued

    /** Readies a pooled op for its next use: [body] at [qos], not yet sent. Only while the op holds no place. */
    internal fun reuse(
        body: PublishBody,
        qos: QoS,
    ) {
        this.body = body
        this.qos = qos
        stage = Stage.Queued
        sentAt = 0
        link = 0
    }

    internal fun delivery(redelivery: Boolean): Delivery {
        val id = PacketId.of(packetId)
        val d =
            when (qos) {
                QoS.AtMostOnce -> Delivery.AtMostOnce
                QoS.AtLeastOnce -> Delivery.atLeastOnce(id)
                QoS.ExactlyOnce -> Delivery.exactlyOnce(id)
            }
        return if (redelivery) d.redelivered() else d
    }

    internal enum class Stage { Queued, Sent, Released }
}

/** What the broker kept of the session when a link was accepted: its CONNACK's Session Present, as a type. */
internal enum class SessionAtBroker {
    /** Session Present: the broker holds the subscriptions this client's session had. */
    Kept,

    /** A fresh session: the broker holds none. */
    Lost,
}

/** What the lane does with a SUBSCRIBE or UNSUBSCRIBE it is about to write (again). */
internal sealed interface Standing {
    /** Write it. */
    object Wanted : Standing

    /** Do not: nobody wants its answer, and what it was for is undone or never was. It is settled [MqttOutcome.WITHDRAWN]. */
    object Unwanted : Standing
}

/** A SUBSCRIBE or UNSUBSCRIBE; settles with [codes] filled at its SUBACK / UNSUBACK. */
internal abstract class ListOp(
    machines: MqttMachines<*>,
    internal val body: ListBody,
) : MqttOp(machines) {
    internal var sent: Boolean = false

    /**
     * Lane, just before this is written for the first time ([sent] is false) or again after a lost link ([sent]), with what
     * the broker kept of [broker]. An UNSUBSCRIBE is worth nothing to a broker that lost the session (3.1.1 3.1.2.4, 5.0 4.1:
     * its subscriptions are in the session state). A SUBSCRIBE decides by who still reads its filter ([ClientCore]).
     */
    open fun standing(broker: SessionAtBroker): Standing =
        if (body.type == PacketType.Unsubscribe && broker == SessionAtBroker.Lost) Standing.Unwanted else Standing.Wanted

    /** The server's code per entry, once answered. */
    var codes: IntArray = NoCodes
        internal set

    private companion object {
        val NoCodes = IntArray(0)
    }
}

/** Our orderly end: DISCONNECT, then the link's end. Settles Written. */
internal abstract class DisconnectOp(
    machines: MqttMachines<*>,
) : MqttOp(machines)
