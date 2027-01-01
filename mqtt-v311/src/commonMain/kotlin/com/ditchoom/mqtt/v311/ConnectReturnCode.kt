@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.WireCode

/** A CONNACK return code (§3.2.2.3). Frozen: the 3.1.1 set never grows; other bytes are [Unrecognized]. */
sealed interface ConnectReturnCode : WireCode {
    val raw: Int

    override val wire: Long get() = raw.toLong()

    override val name: String get() = toString()

    /** What the refusal asks of the caller: a login (4, 5), a server that is not there (3), a no (1, 2), a server that broke the protocol. */
    override val kind: FailureKind
        get() =
            when (this) {
                Accepted, ServerUnavailable -> FailureKind.noConnection
                UnacceptableProtocolVersion, IdentifierRejected -> FailureKind.declined
                BadUsernameOrPassword, NotAuthorized -> FailureKind.loginNeeded
                is Unrecognized -> FailureKind.peerBroken
            }

    object Accepted : ConnectReturnCode {
        override val raw: Int get() = 0

        override fun toString(): String = "Accepted"
    }

    object UnacceptableProtocolVersion : Refusal {
        override val raw: Int get() = 1

        override fun toString(): String = "UnacceptableProtocolVersion"
    }

    object IdentifierRejected : Refusal {
        override val raw: Int get() = 2

        override fun toString(): String = "IdentifierRejected"
    }

    object ServerUnavailable : Refusal {
        override val raw: Int get() = 3

        override fun toString(): String = "ServerUnavailable"
    }

    object BadUsernameOrPassword : Refusal {
        override val raw: Int get() = 4

        override fun toString(): String = "BadUsernameOrPassword"
    }

    object NotAuthorized : Refusal {
        override val raw: Int get() = 5

        override fun toString(): String = "NotAuthorized"
    }

    /** Every code but [Accepted]: the server refused the connection. */
    sealed interface Refusal : ConnectReturnCode

    /** A byte 3.1.1 does not define (6 to 255), taken as a refusal. One shared instance per byte. */
    class Unrecognized private constructor(
        override val raw: Int,
    ) : Refusal {
        override fun toString(): String = "ConnectReturnCode.Unrecognized($raw)"

        internal companion object {
            val table: Array<Unrecognized> = Array(256) { Unrecognized(it) }
        }
    }

    companion object {
        fun of(raw: Int): ConnectReturnCode =
            when (raw) {
                0 -> Accepted
                1 -> UnacceptableProtocolVersion
                2 -> IdentifierRejected
                3 -> ServerUnavailable
                4 -> BadUsernameOrPassword
                5 -> NotAuthorized
                else -> Unrecognized.table[raw and 0xFF]
            }
    }
}
