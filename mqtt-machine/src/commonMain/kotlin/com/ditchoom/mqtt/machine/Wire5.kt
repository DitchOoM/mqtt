@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.v5.AckProperties
import com.ditchoom.mqtt.v5.ConnAckReason
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Mqtt5ConnAck
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Disconnect
import com.ditchoom.mqtt.v5.Mqtt5Empty
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind
import com.ditchoom.mqtt.v5.Mqtt5PubRelKind
import com.ditchoom.mqtt.v5.Mqtt5Publish
import com.ditchoom.mqtt.v5.Mqtt5SubAck
import com.ditchoom.mqtt.v5.Mqtt5Subscribe
import com.ditchoom.mqtt.v5.Mqtt5Subscription
import com.ditchoom.mqtt.v5.Mqtt5UnsubAck
import com.ditchoom.mqtt.v5.Mqtt5Unsubscribe
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PubRelReason
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.SubscribeProperties
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.ResetCode

/** MQTT 5.0 over the hand-written codecs. Its end code is the DISCONNECT reason; our window is the Receive Maximum. */
internal class Wire5(
    private val connect: Mqtt5Connect,
) : HandWrittenWire<DisconnectReason>(ProtocolVersion.V5) {
    private val connectBytes = connect.wireSize()

    override val keepAliveSeconds: Int get() = connect.keepAlive.seconds
    override val inboundWindow: Int get() = connect.properties.receiveMaximum.value
    override val pastWindow: PastWindow get() = PastWindow.Violation

    override fun connectSize(): Int = connectBytes

    override fun writeConnect(out: WriteBuffer) = connect.encodeInto(out)

    override fun connAck(input: ReadBuffer): ConnAckView {
        val ack = Mqtt5ConnAck.decode(input, header)
        val p = ack.properties
        return ConnAckView.of(
            ack.reason.raw,
            ack.sessionPresent == SessionPresent.Present,
            p.receiveMaximum.value,
            p.serverKeepAlive.fold({ -1 }, { it.seconds }),
        )
    }

    override fun refusal(reason: Int): EndDetail = ConnectRefused(ConnAckReason.of(reason))

    override fun publishDelivery(input: ReadBuffer): Delivery = Mqtt5Publish.head(input, header).delivery

    override fun ack(input: ReadBuffer): AckView =
        when (header.type) {
            PacketType.PubAck -> AckView(Mqtt5PubAckKind.PubAck.decode(input, header).let { it.packetId.value or (it.reason.raw shl 16) })
            PacketType.PubRec -> AckView(Mqtt5PubAckKind.PubRec.decode(input, header).let { it.packetId.value or (it.reason.raw shl 16) })
            PacketType.PubRel -> AckView(Mqtt5PubRelKind.PubRel.decode(input, header).let { it.packetId.value or (it.reason.raw shl 16) })
            else -> AckView(Mqtt5PubRelKind.PubComp.decode(input, header).let { it.packetId.value or (it.reason.raw shl 16) })
        }

    override fun listAck(input: ReadBuffer): ListAckView =
        if (header.type == PacketType.UnsubAck) {
            val ack = Mqtt5UnsubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.reasons.size) { ack.reasons[it].raw })
        } else {
            val ack = Mqtt5SubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.reasons.size) { ack.reasons[it].raw })
        }

    override fun checkEmpty() = Mqtt5Empty.PingResp.check(header)

    override fun disconnect(input: ReadBuffer): DisconnectReason = Mqtt5Disconnect.decode(input, header).reason

    override fun ackSize(reason: Int): Int = if (reason == 0) 4 else 5

    override fun writeAck(
        out: WriteBuffer,
        type: PacketType,
        id: Int,
        reason: Int,
    ) {
        val packetId = PacketId.unchecked(id)
        when (type) {
            PacketType.PubAck -> Mqtt5PubAckKind.PubAck.encodeInto(out, packetId, PubAckReason.of(reason), AckProperties.None)
            PacketType.PubRec -> Mqtt5PubAckKind.PubRec.encodeInto(out, packetId, PubAckReason.of(reason), AckProperties.None)
            PacketType.PubRel -> Mqtt5PubRelKind.PubRel.encodeInto(out, packetId, PubRelReason.of(reason), AckProperties.None)
            else -> Mqtt5PubRelKind.PubComp.encodeInto(out, packetId, PubRelReason.of(reason), AckProperties.None)
        }
    }

    override fun writePingRequest(out: WriteBuffer) = Mqtt5Empty.PingReq.encodeInto(out)

    override fun disconnectSize(reason: DisconnectReason): Int = Mqtt5Disconnect(reason).wireSize()

    override fun writeDisconnect(
        out: WriteBuffer,
        reason: DisconnectReason,
    ) = Mqtt5Disconnect(reason).encodeInto(out)

    override val normal: DisconnectReason get() = ReasonCode.NormalDisconnection

    /** §4.13: a malformed packet is 0x81, a broken rule 0x82, one too large 0x95. */
    override fun violation(failure: DecodeFailure): DisconnectReason =
        when (failure) {
            is DecodeFailure.Malformed -> ReasonCode.MalformedPacket
            is DecodeFailure.ProtocolError -> ReasonCode.ProtocolError
            is DecodeFailure.TooLarge -> ReasonCode.PacketTooLarge
        }

    override val protocolError: DisconnectReason get() = ReasonCode.ProtocolError

    override val windowExceeded: DisconnectReason get() = ReasonCode.ReceiveMaximumExceeded

    override fun reset(code: ResetCode): DisconnectReason = DisconnectReason.of(code.raw.toInt() and 0xFF)
}

/** A 5.0 PUBLISH to send. Sized (and so checked) when built. */
internal class Publish5(
    private val topic: String,
    private val payload: ReadBuffer,
    private val retain: Retain,
    private val properties: PublishProperties,
    delivery: Delivery,
) : PublishBody {
    override val size: Int = Mqtt5Publish.wireSize(delivery, topic, properties, payload.remaining())

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt5Publish.encodeInto(out, delivery, retain, topic, properties, payload)
}

/** A 5.0 SUBSCRIBE to send. */
internal class Subscribe5(
    private val subscriptions: List<Mqtt5Subscription>,
    private val properties: SubscribeProperties,
) : ListBody {
    override val type: PacketType get() = PacketType.Subscribe
    override val size: Int = Mqtt5Subscribe(PacketId.of(1), subscriptions).withProperties(properties).wireSize()

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt5Subscribe(PacketId.unchecked(id), subscriptions).withProperties(properties).encodeInto(out)
}

/** A 5.0 UNSUBSCRIBE to send. */
internal class Unsubscribe5(
    private val filters: List<String>,
    private val userProperties: UserProperties,
) : ListBody {
    override val type: PacketType get() = PacketType.Unsubscribe
    override val size: Int = Mqtt5Unsubscribe(PacketId.of(1), filters).withUserProperties(userProperties).wireSize()

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt5Unsubscribe(PacketId.unchecked(id), filters).withUserProperties(userProperties).encodeInto(out)
}
