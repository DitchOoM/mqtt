@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.ConnectRefused
import com.ditchoom.mqtt.ConnectRefusedForNow
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v5.Authentication
import com.ditchoom.mqtt.v5.BinaryProperty
import com.ditchoom.mqtt.v5.ConnAckReason
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Mqtt5Credentials
import com.ditchoom.mqtt.v5.Mqtt5Will
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PubRelReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.TextProperty
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.mqtt.wire.AckProperties
import com.ditchoom.mqtt.wire.ConnectFlags
import com.ditchoom.mqtt.wire.DisconnectProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Connect
import com.ditchoom.mqtt.wire.Mqtt5Disconnect
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.mqtt.wire.Mqtt5PingKind
import com.ditchoom.mqtt.wire.Mqtt5PubAckKind
import com.ditchoom.mqtt.wire.Mqtt5PubRelKind
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.Mqtt5SubAck
import com.ditchoom.mqtt.wire.Mqtt5Subscribe
import com.ditchoom.mqtt.wire.Mqtt5TopicFilter
import com.ditchoom.mqtt.wire.Mqtt5UnsubAck
import com.ditchoom.mqtt.wire.Mqtt5Unsubscribe
import com.ditchoom.mqtt.wire.ProtocolLevel
import com.ditchoom.mqtt.wire.ProtocolName
import com.ditchoom.mqtt.wire.ProtocolNameLength
import com.ditchoom.mqtt.wire.TopicAliasMaximum
import com.ditchoom.mqtt.wire.UnsubscribeProperties
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.mqtt.v5.ConnectProperties as ConnectSettings
import com.ditchoom.mqtt.v5.Mqtt5Connect as Connect5
import com.ditchoom.mqtt.v5.Mqtt5Subscription as Subscription5
import com.ditchoom.mqtt.v5.PublishProperties as PublishSettings
import com.ditchoom.mqtt.v5.SubscribeProperties as SubscribeSettings
import com.ditchoom.mqtt.v5.WillProperties as WillSettings
import com.ditchoom.mqtt.wire.ConnectProperties as WireConnectProperties
import com.ditchoom.mqtt.wire.Mqtt5Subscription as WireSubscription5
import com.ditchoom.mqtt.wire.PublishProperties as WirePublishProperties
import com.ditchoom.mqtt.wire.SubscribeProperties as WireSubscribeProperties
import com.ditchoom.mqtt.wire.WillProperties as WireWillProperties

/** MQTT 5.0 over the generated codecs. Its end code is the DISCONNECT reason; our window is the Receive Maximum. */
internal class Wire5(
    connect: Connect5,
) : GeneratedWire<DisconnectReason>(ProtocolVersion.V5) {
    override val keepAliveSeconds: Int = connect.keepAlive.seconds
    override val inboundWindow: Int = connect.properties.receiveMaximum.value
    private val keepAlive = connect.keepAlive
    private val clientId = connect.clientId
    private val properties = wireProperties(connect.properties)
    private val willProperties: WireWillProperties =
        when (val w = connect.will) {
            Mqtt5Will.None -> WireWillProperties.None
            is Mqtt5Will.Message -> wireProperties(w.properties)
        }
    private val willTopic: TextProperty =
        when (val w = connect.will) {
            Mqtt5Will.None -> TextProperty.Absent
            is Mqtt5Will.Message -> TextProperty.Present(w.topic.toString())
        }
    private val willPayload: BinaryProperty =
        when (val w = connect.will) {
            Mqtt5Will.None -> BinaryProperty.Absent
            is Mqtt5Will.Message -> BinaryProperty.Present(w.payload)
        }
    private val username: TextProperty =
        when (val c = connect.credentials) {
            Mqtt5Credentials.None, is Mqtt5Credentials.Password -> TextProperty.Absent
            is Mqtt5Credentials.Username -> TextProperty.Present(c.username)
            is Mqtt5Credentials.UsernameAndPassword -> TextProperty.Present(c.username)
        }
    private val password: BinaryProperty =
        when (val c = connect.credentials) {
            Mqtt5Credentials.None, is Mqtt5Credentials.Username -> BinaryProperty.Absent
            is Mqtt5Credentials.Password -> BinaryProperty.Present(c.password)
            is Mqtt5Credentials.UsernameAndPassword -> BinaryProperty.Present(c.password)
        }
    private val flags: ConnectFlags =
        when (val w = connect.will) {
            Mqtt5Will.None -> ConnectFlags.of(connect.sessionStart, willTopic, QoS.AtMostOnce, Retain.NotRetained, username, password)
            is Mqtt5Will.Message -> ConnectFlags.of(connect.sessionStart, willTopic, w.qos, w.retain, username, password)
        }

    private val connectBytes =
        Mqtt5Connect.wireSize(flags, properties, clientId, willProperties, willTopic, willPayload, username, password)

    override val pastWindow: PastWindow get() = PastWindow.Violation

    override fun frame(
        input: ReadBuffer,
        maxBytes: Int,
    ): FramePeek = Mqtt5Frames.peek(input, maxBytes)

    override fun frameHeader(input: ReadBuffer): FramePeek = Mqtt5Frames.peekHeader(input, Int.MAX_VALUE)

    override fun message(nibble: Int): PacketType = Mqtt5Frames.message(nibble)

    override fun connectSize(): Int = connectBytes

    override fun writeConnect(out: WriteBuffer) =
        Mqtt5Connect.encodeInto(
            out,
            ProtocolNameLength.Four,
            ProtocolName.Mqtt,
            ProtocolLevel.V5,
            flags,
            keepAlive,
            properties,
            clientId,
            willProperties,
            willTopic,
            willPayload,
            username,
            password,
        )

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

    override fun refusal(reason: Int): Failure =
        ConnAckReason.of(reason).let {
            if (mayPass(it)) ConnectRefusedForNow(it) else ConnectRefused(it)
        }

    /** A CONNACK refusal that may pass: the server is unavailable or busy, or a quota or the connection rate is spent. */
    private fun mayPass(code: ConnAckReason): Boolean =
        code == ReasonCode.ServerUnavailable ||
            code == ReasonCode.ServerBusy ||
            code == ReasonCode.QuotaExceeded ||
            code == ReasonCode.ConnectionRateExceeded

    override fun publishDelivery(input: ReadBuffer): Delivery = Mqtt5Publish.head(input, header).delivery

    override fun inbound(input: ReadBuffer): InboundView {
        val frame = Mqtt5Frames.peek(input, Int.MAX_VALUE).fold({ it }, { throw IllegalStateException("not a whole PUBLISH") })
        val head = Mqtt5Publish.head(input, frame)
        return InboundView.of(frame.flags, frame.headerBytes + 2, head.topicLength, head.payloadOffset(input))
    }

    override fun ack(input: ReadBuffer): AckView =
        when (header.typeNibble) {
            4 -> Mqtt5PubAckKind.PubAck.decode(input, header).let { AckView(it.packetId.value or (it.reason.raw shl 16)) }
            5 -> Mqtt5PubAckKind.PubRec.decode(input, header).let { AckView(it.packetId.value or (it.reason.raw shl 16)) }
            6 -> Mqtt5PubRelKind.PubRel.decode(input, header).let { AckView(it.packetId.value or (it.reason.raw shl 16)) }
            else -> Mqtt5PubRelKind.PubComp.decode(input, header).let { AckView(it.packetId.value or (it.reason.raw shl 16)) }
        }

    override fun listAck(input: ReadBuffer): ListAckView =
        if (header.typeNibble == PacketType.UnsubAck.nibble) {
            val ack = Mqtt5UnsubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.reasons.size) { ack.reasons[it].raw })
        } else {
            val ack = Mqtt5SubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.reasons.size) { ack.reasons[it].raw })
        }

    override fun definedListCode(
        type: PacketType,
        raw: Int,
    ): Boolean =
        if (type == PacketType.UnsubAck) {
            raw == 0x00 || raw == 0x11 || raw == 0x80 || raw == 0x83 || raw == 0x87 || raw == 0x8F || raw == 0x91
        } else {
            raw <= 2 ||
                raw == 0x80 ||
                raw == 0x83 ||
                raw == 0x87 ||
                raw == 0x8F ||
                raw == 0x91 ||
                raw == 0x97 ||
                raw == 0x9E ||
                raw == 0xA1 ||
                raw == 0xA2
        }

    override fun checkEmpty() {
        Mqtt5PingKind.PingResp.decode(packet, header)
    }

    override fun disconnect(input: ReadBuffer): End = End.PeerClosed(Mqtt5Disconnect.decode(input, header).reason, PeerReason.None)

    override fun ackSize(reason: Int): Int = Mqtt5PubAckKind.PubAck.wireSize(PubAckReason.of(reason), AckProperties.None)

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

    override fun writePingRequest(out: WriteBuffer) = Mqtt5PingKind.PingReq.encodeInto(out)

    override fun disconnectSize(reason: DisconnectReason): Int = disconnectOf(reason).wireSize()

    override fun writeDisconnect(
        out: WriteBuffer,
        reason: DisconnectReason,
    ) = disconnectOf(reason).encodeInto(out)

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

    override val topicAliasMaximum: Int = connect.properties.topicAliasMaximum

    override fun topicAlias(input: ReadBuffer): Int = Mqtt5Publish.head(input, header).topicAlias(input).fold({ 0 }, { it })

    override val topicAliasInvalid: DisconnectReason get() = ReasonCode.TopicAliasInvalid

    private fun disconnectOf(reason: DisconnectReason): Mqtt5Disconnect =
        if (reason == ReasonCode.NormalDisconnection) Mqtt5Disconnect.Normal else Mqtt5Disconnect(reason, DisconnectProperties.None)
}

/** A 5.0 PUBLISH to send. Sized (and so checked) when built. */
internal class Publish5(
    private var topic: TopicName,
    private var payload: ReadBuffer,
    private var retain: Retain,
    properties: PublishSettings,
    delivery: Delivery,
) : PublishBody {
    private var properties = wireProperties(properties)

    override var size: Int = Mqtt5Publish.wireSize(delivery, topic.toString(), this.properties, payload.remaining())
        private set

    /** This body, now [topic] with [payload] at [delivery]. Checks (and may throw) before changing anything. */
    fun reset(
        topic: TopicName,
        payload: ReadBuffer,
        retain: Retain,
        properties: PublishSettings,
        delivery: Delivery,
    ) {
        val wire = wireProperties(properties)
        size = Mqtt5Publish.wireSize(delivery, topic.toString(), wire, payload.remaining())
        this.properties = wire
        this.topic = topic
        this.payload = payload
        this.retain = retain
    }

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt5Publish.encodeInto(out, delivery, retain, topic.toString(), properties, payload)
}

/** A 5.0 SUBSCRIBE to send. */
internal class Subscribe5(
    subscriptions: List<Subscription5>,
    properties: SubscribeSettings,
) : ListBody {
    private val subscriptions = subscriptions.map { WireSubscription5(it.filter.toString(), it.options) }
    private val properties =
        if (properties === SubscribeSettings.None) {
            WireSubscribeProperties.None
        } else {
            WireSubscribeProperties.None
                .withSubscriptionIdentifier(properties.subscriptionIdentifier)
                .withUserProperties(properties.userProperties)
        }

    override val type: PacketType get() = PacketType.Subscribe
    override val size: Int = Mqtt5Subscribe.wireSize(this.properties, this.subscriptions)

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt5Subscribe.encodeInto(out, PacketId.unchecked(id), properties, subscriptions)
}

/** A 5.0 UNSUBSCRIBE to send. */
internal class Unsubscribe5(
    filters: List<TopicFilter>,
    userProperties: UserProperties,
) : ListBody {
    // The generated wire model carries text; the filters are valid, so this converts and cannot refuse.
    private val filters = filters.map { Mqtt5TopicFilter(it.toString()) }
    private val properties =
        if (userProperties.size == 0) UnsubscribeProperties.None else UnsubscribeProperties.None.withUserProperties(userProperties)

    override val type: PacketType get() = PacketType.Unsubscribe
    override val size: Int = Mqtt5Unsubscribe(PacketId.of(1), properties, this.filters).wireSize()

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt5Unsubscribe(PacketId.unchecked(id), properties, filters).encodeInto(out)
}

/*
 * The application's 5.0 settings (mqtt-v5's property types) as the generated blocks carry them. The blocks hold the
 * same values; the empty settings map to the shared empty block, which the codecs size without reading.
 */

private fun wireProperties(p: ConnectSettings): WireConnectProperties {
    val auth = p.authentication
    return WireConnectProperties.None
        .withSessionExpiry(p.sessionExpiry)
        .withReceiveMaximum(p.receiveMaximum)
        .withMaximumPacketSize(p.maximumPacketSize)
        .withTopicAliasMaximum(TopicAliasMaximum(p.topicAliasMaximum))
        .withResponseInformation(p.responseInformation)
        .withProblemInformation(p.problemInformation)
        .withUserProperties(p.userProperties)
        .withAuthenticationMethod(
            when (auth) {
                Authentication.None -> TextProperty.Absent
                is Authentication.Method -> TextProperty.Present(auth.method)
            },
        ).withAuthenticationData(
            when (auth) {
                Authentication.None -> BinaryProperty.Absent
                is Authentication.Method -> auth.data
            },
        )
}

private fun wireProperties(p: WillSettings): WireWillProperties =
    WireWillProperties.None
        .withWillDelay(p.willDelay)
        .withPayloadFormat(p.payloadFormat)
        .withMessageExpiry(p.messageExpiry)
        .withContentType(p.contentType)
        .withResponseTopic(p.responseTopic)
        .withCorrelationData(p.correlationData)
        .withUserProperties(p.userProperties)

private fun wireProperties(p: PublishSettings): WirePublishProperties =
    if (p === PublishSettings.None) {
        WirePublishProperties.None
    } else {
        WirePublishProperties.None
            .withPayloadFormat(p.payloadFormat)
            .withMessageExpiry(p.messageExpiry)
            .withTopicAlias(p.topicAlias)
            .withResponseTopic(p.responseTopic)
            .withCorrelationData(p.correlationData)
            .withUserProperties(p.userProperties)
            .withSubscriptionIdentifiers(p.subscriptionIdentifiers)
            .withContentType(p.contentType)
    }
