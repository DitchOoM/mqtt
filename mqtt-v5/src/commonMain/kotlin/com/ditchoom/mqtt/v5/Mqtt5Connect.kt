@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicName

/** The Will of a 5.0 CONNECT (§3.1.2.5, §3.1.3.2). */
sealed interface Mqtt5Will {
    object None : Mqtt5Will {
        override fun toString(): String = "Mqtt5Will.None"
    }

    /** [payload]'s remaining bytes are the message; the codec never moves its position. */
    class Message(
        val topic: TopicName,
        val payload: ReadBuffer,
        val qos: QoS,
        val retain: Retain,
        val properties: WillProperties,
    ) : Mqtt5Will {
        override fun toString(): String = "Mqtt5Will.Message($topic, ${payload.remaining()} B, $qos, $retain, $properties)"
    }
}

/** 5.0 credentials (§3.1.3.5, §3.1.3.6): unlike 3.1.1, a password may come without a user name. */
sealed interface Mqtt5Credentials {
    object None : Mqtt5Credentials {
        override fun toString(): String = "Mqtt5Credentials.None"
    }

    class Username(
        val username: String,
    ) : Mqtt5Credentials {
        override fun toString(): String = "Mqtt5Credentials.Username($username)"
    }

    class Password(
        val password: ReadBuffer,
    ) : Mqtt5Credentials {
        override fun toString(): String = "Mqtt5Credentials.Password(${password.remaining()} B)"
    }

    class UsernameAndPassword(
        val username: String,
        val password: ReadBuffer,
    ) : Mqtt5Credentials {
        override fun toString(): String = "Mqtt5Credentials.UsernameAndPassword($username, ${password.remaining()} B)"
    }
}

/**
 * A 5.0 CONNECT (§3.1). Built from a client identifier, then `with…` for the rest: defaults are a
 * 60 s keep alive, [SessionPolicy.Automatic], no will, no credentials and [ConnectProperties.Default].
 */
class Mqtt5Connect private constructor(
    val clientId: String,
    val keepAlive: KeepAlive,
    val sessionPolicy: SessionPolicy,
    val will: Mqtt5Will,
    val credentials: Mqtt5Credentials,
    val properties: ConnectProperties,
) {
    constructor(clientId: String) : this(
        clientId,
        KeepAlive.seconds(60),
        SessionPolicy.Automatic,
        Mqtt5Will.None,
        Mqtt5Credentials.None,
        ConnectProperties.Default,
    )

    fun withKeepAlive(v: KeepAlive) = Mqtt5Connect(clientId, v, sessionPolicy, will, credentials, properties)

    /** Sends [v] on every CONNECT: what the app chose always wins over the default ([SessionPolicy.Automatic]). */
    fun withSessionStart(v: SessionStart) = Mqtt5Connect(clientId, keepAlive, SessionPolicy.always(v), will, credentials, properties)

    fun withWill(v: Mqtt5Will) = Mqtt5Connect(clientId, keepAlive, sessionPolicy, v, credentials, properties)

    fun withCredentials(v: Mqtt5Credentials) = Mqtt5Connect(clientId, keepAlive, sessionPolicy, will, v, properties)

    fun withProperties(v: ConnectProperties) = Mqtt5Connect(clientId, keepAlive, sessionPolicy, will, credentials, v)

    override fun toString(): String = "Mqtt5Connect($clientId, $keepAlive, $sessionPolicy, $will, $credentials, $properties)"

    companion object
}
