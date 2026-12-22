package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.connection.MqttCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.render
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation

/**
 * The server broke a rule of MQTT and the client closed the link for it (§4.13: DISCONNECT with the reason on 5.0, the
 * network connection closed on 3.1.1). The layer under [End.Violated] for this protocol; the leaves' [code] is the 5.0
 * reason both versions are described by (a neutral [WireCode]; 5.0 callers read it typed with `reason5` in `com.ditchoom.mqtt.v5`).
 */
public sealed interface MqttViolation : Violation {
    override val at: FrameKind get() = FrameKind.None

    override val evidence: Evidence get() = Evidence.None
}

/** Received bytes are not an acceptable packet: [failure] says which rule. */
public class MalformedPacket(
    public val failure: DecodeFailure,
) : MqttViolation {
    override val code: WireCode =
        when (failure) {
            is DecodeFailure.Malformed -> MqttCode.MalformedPacket
            is DecodeFailure.ProtocolError -> MqttCode.ProtocolError
            is DecodeFailure.TooLarge -> MqttCode.PacketTooLarge
        }
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.13, 3.1.1 section 4.8")
    override val path: String get() = "Mqtt/Packet/MalformedPacket"

    override fun toString(): String = render()
}

/** The server sent a packet a client never receives, or one before CONNACK. */
public class UnexpectedPacket(
    public val type: PacketType,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.13")
    override val path: String get() = "Mqtt/Packet/UnexpectedPacket"

    override fun toString(): String = render()
}

/** The server sent more unacknowledged QoS 1/2 PUBLISHes than the Receive Maximum ([window]) we announced. */
public class ReceiveMaximumExceeded(
    public val window: Int,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.ReceiveMaximumExceeded
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.3.4")
    override val path: String get() = "Mqtt/Flow/ReceiveMaximumExceeded"

    override fun toString(): String = render()
}

/** The server sent a Topic Alias past the Topic Alias Maximum ([maximum]) our CONNECT announced: 0, the default, accepts none. */
public class InvalidTopicAlias(
    public val alias: Int,
    public val maximum: Int,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.TopicAliasInvalid
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.3.2.3.4")
    override val path: String get() = "Mqtt/Publish/InvalidTopicAlias"

    override fun toString(): String = render()
}

/** The server sent a PUBLISH with only a Topic Alias ([alias]) that no earlier PUBLISH on this connection set. */
public class UnknownTopicAlias(
    public val alias: Int,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.3.2.3.4")
    override val path: String get() = "Mqtt/Publish/UnknownTopicAlias"

    override fun toString(): String = render()
}

/**
 * The leaves of [MqttViolation] an app may relax with `MqttSettings.tolerate`: declared once here so a leaf is
 * `object X : MqttTolerable`, not a restatement of the protocol. A rule with no [Tolerable] (every other leaf) cannot be
 * named by `tolerate`: it does not compile.
 */
public interface MqttTolerable :
    MqttViolation,
    Tolerable<MqttViolation>

/** A SUBACK or UNSUBACK entry carries code [raw], which the specification reserves (a code no version defines for [type]). Refused. */
public class ReservedAckCode(
    public val type: PacketType,
    public val raw: Int,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.9.3 and 3.11.3, 3.1.1 section 3.9.3")
    override val path: String get() = "Mqtt/Ack/ReservedAckCode"

    override fun toString(): String = render()
}

/** The server acknowledged packet identifier [id] with [type], and no operation of this session ever used that identifier. Refused. */
public class UnknownPacketId(
    public val type: PacketType,
    public val id: Int,
) : MqttViolation {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.3.2 and 4.3.3, 3.1.1 section 4.3.2")
    override val path: String get() = "Mqtt/Ack/UnknownPacketId"

    override fun toString(): String = render()
}

/**
 * The server acknowledged an operation that already finished: a second PUBACK, PUBCOMP, SUBACK or UNSUBACK for a packet
 * identifier this session used before. Refused, unless the app tolerates it (some brokers repeat an ack after a
 * reconnect); then it is dropped and reported as `PeerRuleTolerated`. A singleton, so the machine tells it by identity.
 */
public object LateDuplicateAck : MqttTolerable {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 4.3.2, 3.1.1 section 4.3.2")
    override val path: String get() = "Mqtt/Ack/LateDuplicateAck"

    override fun toString(): String = render()
}

/** The server said Session Present = 1 where the client holds no session at the server (MQTT-3.2.2-1: after Clean Start = 1; MQTT-3.2.2-4: no link was ever accepted). */
public object SessionPresentAfterCleanStart : MqttViolation {
    override val code: WireCode get() = MqttCode.ProtocolError
    override val spec: SpecRef get() = SpecRef("MQTT 5.0 section 3.2.2.1.1, 3.1.1 section 3.2.2.2 (MQTT-3.2.2-1)")
    override val path: String get() = "Mqtt/Session/SessionPresentAfterCleanStart"

    override fun toString(): String = render()
}

/** What MQTT declares about its violations: every leaf, the one that may be relaxed, and the server bytes that provoke each. */
public object MqttConformance : Conformance<MqttViolation> {
    override val protocol: String get() = "Mqtt"
    override val leaves: List<MqttViolation> =
        listOf(
            MalformedPacket(DecodeFailure.ReservedPacketType(0)),
            UnexpectedPacket(PacketType.PingReq),
            ReceiveMaximumExceeded(1),
            InvalidTopicAlias(1, 0),
            UnknownTopicAlias(1),
            ReservedAckCode(PacketType.SubAck, 0x05),
            UnknownPacketId(PacketType.PubAck, 1),
            LateDuplicateAck,
            SessionPresentAfterCleanStart,
        )
}
