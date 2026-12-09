package com.ditchoom.mqtt

import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.render

/**
 * The server broke a rule of MQTT and the client closed the link for it (§4.13: DISCONNECT with the reason on 5.0, the
 * network connection closed on 3.1.1). The layer under [End.Violated] for this protocol; the leaves' [code] is the 5.0
 * reason both versions are described by.
 */
public sealed interface MqttViolation : End.Violated {
    override val at: FrameKind get() = FrameKind.None

    override val evidence: Evidence get() = Evidence.None
}

/** Received bytes are not an acceptable packet: [failure] says which rule. */
public class MalformedPacket(
    public val failure: DecodeFailure,
) : MqttViolation {
    override val code: WireCode =
        when (failure) {
            is DecodeFailure.Malformed -> ReasonCode.MalformedPacket
            is DecodeFailure.ProtocolError -> ReasonCode.ProtocolError
            is DecodeFailure.TooLarge -> ReasonCode.PacketTooLarge
        }
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.13, 3.1.1 section 4.8")
    override val path: String get() = "Mqtt/Packet/MalformedPacket"

    override fun toString(): String = render()
}

/** The server sent a packet a client never receives, or one before CONNACK. */
public class UnexpectedPacket(
    public val type: PacketType,
) : MqttViolation {
    override val code: WireCode get() = ReasonCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.13")
    override val path: String get() = "Mqtt/Packet/UnexpectedPacket"

    override fun toString(): String = render()
}

/** The server sent more unacknowledged QoS 1/2 PUBLISHes than the Receive Maximum ([window]) we announced. */
public class ReceiveMaximumExceeded(
    public val window: Int,
) : MqttViolation {
    override val code: WireCode get() = ReasonCode.ReceiveMaximumExceeded
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.3.4")
    override val path: String get() = "Mqtt/Flow/ReceiveMaximumExceeded"

    override fun toString(): String = render()
}
