@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter

/** One topic filter of a 3.1.1 SUBSCRIBE and the QoS it asks for. */
class Mqtt311Subscription(
    val filter: TopicFilter,
    val qos: QoS,
) {
    override fun toString(): String = "Mqtt311Subscription($filter, $qos)"
}

/** A SUBACK return code (§3.9.3). Frozen: other bytes are [Unrecognized]. */
sealed interface SubAckReturnCode {
    val raw: Int

    /** The subscription is in place at this maximum QoS. */
    sealed interface Granted : SubAckReturnCode {
        val qos: QoS
    }

    object GrantedQoS0 : Granted {
        override val raw: Int get() = 0
        override val qos: QoS get() = QoS.AtMostOnce
    }

    object GrantedQoS1 : Granted {
        override val raw: Int get() = 1
        override val qos: QoS get() = QoS.AtLeastOnce
    }

    object GrantedQoS2 : Granted {
        override val raw: Int get() = 2
        override val qos: QoS get() = QoS.ExactlyOnce
    }

    object Failure : SubAckReturnCode {
        override val raw: Int get() = 0x80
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
