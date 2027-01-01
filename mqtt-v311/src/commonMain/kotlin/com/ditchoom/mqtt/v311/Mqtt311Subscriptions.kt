@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.WireCode

/** One topic filter of a 3.1.1 SUBSCRIBE and the QoS it asks for. */
class Mqtt311Subscription(
    val filter: TopicFilter,
    val qos: QoS,
) {
    override fun toString(): String = "Mqtt311Subscription($filter, $qos)"
}

/**
 * A SUBACK return code (§3.9.3). Frozen: other bytes are [Unrecognized]. A [WireCode], so a refused subscribe on 3.1.1
 * reports it (`SubscribeRefused.code`) beside `ConnectReturnCode`.
 */
sealed interface SubAckReturnCode : WireCode {
    val raw: Int

    override val wire: Long get() = raw.toLong()

    override val name: String get() = toString()

    /** What the answer asks of the caller: [Failure] is a no, a byte 3.1.1 does not define is a server that broke the protocol. */
    override val kind: FailureKind
        get() =
            when (this) {
                is Granted -> FailureKind.noConnection
                Failure -> FailureKind.declined
                is Unrecognized -> FailureKind.peerBroken
            }

    /** The subscription is in place at this maximum QoS. */
    sealed interface Granted : SubAckReturnCode {
        val qos: QoS
    }

    object GrantedQoS0 : Granted {
        override val raw: Int get() = 0
        override val qos: QoS get() = QoS.AtMostOnce

        override fun toString(): String = "GrantedQoS0"
    }

    object GrantedQoS1 : Granted {
        override val raw: Int get() = 1
        override val qos: QoS get() = QoS.AtLeastOnce

        override fun toString(): String = "GrantedQoS1"
    }

    object GrantedQoS2 : Granted {
        override val raw: Int get() = 2
        override val qos: QoS get() = QoS.ExactlyOnce

        override fun toString(): String = "GrantedQoS2"
    }

    object Failure : SubAckReturnCode {
        override val raw: Int get() = 0x80

        override fun toString(): String = "Failure"
    }

    /** A byte 3.1.1 does not define. One shared instance per byte. */
    class Unrecognized private constructor(
        override val raw: Int,
    ) : SubAckReturnCode {
        override fun toString(): String = "SubAckReturnCode.Unrecognized($raw)"

        internal companion object {
            val table: Array<Unrecognized> = Array(256) { Unrecognized(it) }
        }
    }

    companion object {
        fun of(raw: Int): SubAckReturnCode =
            when (raw) {
                0 -> GrantedQoS0
                1 -> GrantedQoS1
                2 -> GrantedQoS2
                0x80 -> Failure
                else -> Unrecognized.table[raw and 0xFF]
            }

        fun granted(qos: QoS): Granted =
            when (qos) {
                QoS.AtMostOnce -> GrantedQoS0
                QoS.AtLeastOnce -> GrantedQoS1
                QoS.ExactlyOnce -> GrantedQoS2
            }
    }
}
