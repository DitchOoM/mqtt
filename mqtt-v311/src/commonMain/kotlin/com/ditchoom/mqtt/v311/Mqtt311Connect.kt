@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v311

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionStart
import com.ditchoom.mqtt.core.TopicName

/** The Will of a 3.1.1 CONNECT (§3.1.2.5): none, or a message the server publishes if we vanish. */
sealed interface Mqtt311Will {
    object None : Mqtt311Will {
        override fun toString(): String = "Mqtt311Will.None"
    }

    /** [payload]'s remaining bytes are the message; the codec never moves its position. */
    class Message(
        val topic: TopicName,
        val payload: ReadBuffer,
        val qos: QoS,
        val retain: Retain,
    ) : Mqtt311Will {
        override fun toString(): String = "Mqtt311Will.Message($topic, ${payload.remaining()} B, $qos, $retain)"
    }
}

/** 3.1.1 credentials (§3.1.2.8, §3.1.2.9). A password without a user name cannot be sent on 3.1.1. */
sealed interface Mqtt311Credentials {
    object None : Mqtt311Credentials {
        override fun toString(): String = "Mqtt311Credentials.None"
    }

    class Username(
        val username: String,
    ) : Mqtt311Credentials {
        override fun toString(): String = "Mqtt311Credentials.Username($username)"
    }

    /** [password]'s remaining bytes; the codec never moves its position. */
    class UsernameAndPassword(
        val username: String,
        val password: ReadBuffer,
    ) : Mqtt311Credentials {
        override fun toString(): String = "Mqtt311Credentials.UsernameAndPassword($username, ${password.remaining()} B)"
    }
}

/**
 * A 3.1.1 CONNECT (§3.1). Built from a client identifier, then `with…` for the rest:
 * defaults are a 60 s keep alive, a clean session, no will and no credentials.
 */
class Mqtt311Connect private constructor(
    val clientId: String,
    val keepAlive: KeepAlive,
    val sessionStart: SessionStart,
    val will: Mqtt311Will,
    val credentials: Mqtt311Credentials,
) {
    constructor(clientId: String) : this(clientId, KeepAlive.seconds(60), SessionStart.Clean, Mqtt311Will.None, Mqtt311Credentials.None)

    fun withKeepAlive(keepAlive: KeepAlive): Mqtt311Connect = Mqtt311Connect(clientId, keepAlive, sessionStart, will, credentials)

    fun withSessionStart(sessionStart: SessionStart): Mqtt311Connect = Mqtt311Connect(clientId, keepAlive, sessionStart, will, credentials)

    fun withWill(will: Mqtt311Will): Mqtt311Connect = Mqtt311Connect(clientId, keepAlive, sessionStart, will, credentials)

    fun withCredentials(credentials: Mqtt311Credentials): Mqtt311Connect =
        Mqtt311Connect(clientId, keepAlive, sessionStart, will, credentials)

    override fun toString(): String = "Mqtt311Connect($clientId, $keepAlive, $sessionStart, $will, $credentials)"

    companion object
}
