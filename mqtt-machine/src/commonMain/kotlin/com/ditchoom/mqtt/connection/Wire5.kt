@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.MqttDecodeException
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.WireField
import com.ditchoom.mqtt.client.ConnectRefused
import com.ditchoom.mqtt.client.ConnectRefusedForNow
import com.ditchoom.mqtt.client.SessionExpiry
import com.ditchoom.mqtt.v5.Authentication
import com.ditchoom.mqtt.v5.Availability
import com.ditchoom.mqtt.v5.ConnAckReason
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Credentials
import com.ditchoom.mqtt.v5.Mqtt5Will
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PubRelReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.SubAckReason
import com.ditchoom.mqtt.v5.SubscriptionIdentifier
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.mqtt.wire.AckProperties
import com.ditchoom.mqtt.wire.ConnAckProperties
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
import com.ditchoom.outcome.WireCode
import kotlin.concurrent.Volatile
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
    override val reasons: Reasons = Reasons5

    override val keepAliveSeconds: Int = connect.keepAlive.seconds
    override val inboundWindow: Int = connect.properties.receiveMaximum.value
    private val keepAlive = connect.keepAlive

    /** The client identifier: CONNECT's own, or the one the server assigned (§3.2.2.3.7). Written on the lane, before the link is shown as accepted. */
    @Volatile internal var clientId = connect.clientId
        private set

    /** The last CONNACK's Response Information (§3.2.2.3.15): text of the server's, sent only when CONNECT asked for it. Written as [clientId]. */
    @Volatile internal var responseInformation: TextProperty = TextProperty.Absent
        private set

    // Only the default policy and no Session Expiry of the app's own: the session lives as long as this client object ([MQTT-3.1.2-11]
    // reads 0xFFFFFFFF as "does not expire"), and an orderly close tells the server to forget it. Anything the app chose wins.
    private val leavesSessionOpen = connect.sessionPolicy === SessionPolicy.Automatic && connect.properties.sessionExpiry == Interval.Absent
    private val sentProperties =
        if (leavesSessionOpen) connect.properties.withSessionExpiry(Interval.seconds(DOES_NOT_EXPIRE)) else connect.properties
    private val properties = wireProperties(sentProperties)

    /** The Session Expiry Interval of the link that is up, or was up last: the CONNACK's when it lowered ours (§3.2.2.3.2), else the one CONNECT asked for. */
    internal var grantedExpiry: SessionExpiry = SessionExpiry.ofSeconds(sentProperties.sessionExpiry.fold({ 0L }, { it }))
        private set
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
    private val configuredWill = connect.will

    private fun flagsFor(start: SessionStart): ConnectFlags =
        when (val w = configuredWill) {
            Mqtt5Will.None -> ConnectFlags.of(start, willTopic, QoS.AtMostOnce, Retain.NotRetained, username, password)
            is Mqtt5Will.Message -> ConnectFlags.of(start, willTopic, w.qos, w.retain, username, password)
        }

    private val flags: ConnectFlags = flagsFor(SessionStart.Resume)
    private val cleanFlags: ConnectFlags = flagsFor(SessionStart.Clean)

    private var connectBytes = connectSizeOf()

    private fun connectSizeOf(): Int =
        Mqtt5Connect.wireSize(flags, properties, clientId, willProperties, willTopic, willPayload, username, password)

    override val pastWindow: PastWindow get() = PastWindow.Violation

    /** Whether the link's CONNACK allows Subscription Identifiers; the SUBSCRIBEs this client writes read it. */
    internal val idSupport: IdSupport = IdSupport(SubscriptionIds.Supported)

    override val subscriptionIds: SubscriptionIds get() = idSupport.current

    override var serverLimits: LinkLimits = LinkLimits.None
        private set

    override fun frame(
        input: ReadBuffer,
        maxBytes: Int,
    ): FramePeek = Mqtt5Frames.peek(input, maxBytes)

    override fun frameHeader(input: ReadBuffer): FramePeek = Mqtt5Frames.peekHeader(input, Int.MAX_VALUE)

    override fun message(nibble: Int): PacketType = Mqtt5Frames.message(nibble)

    override fun connectSize(start: SessionStart): Int = connectBytes

    override val firstStart: SessionStart get() = SessionStart.Clean

    override val laterStart: SessionStart =
        when (connect.sessionPolicy) {
            SessionPolicy.Automatic -> SessionStart.Resume
            SessionPolicy.AlwaysClean -> SessionStart.Clean
        }

    override val forgetting: Forgetting = if (leavesSessionOpen) Forgetting.InDisconnect else Forgetting.Never

    override val afterViolation: AfterViolation get() = AfterViolation.SayWhy

    override val staleSession: StaleSession get() = StaleSession.Refused

    override fun outlivesLink(start: SessionStart): Boolean = grantedExpiry !== SessionExpiry.EndsWithConnection

    private fun askedExpiry(): SessionExpiry = SessionExpiry.ofSeconds(sentProperties.sessionExpiry.fold({ 0L }, { it }))

    override fun writeConnect(
        out: WriteBuffer,
        start: SessionStart,
    ) {
        // Until its CONNACK says otherwise, what this CONNECT asks for is in force, not what an earlier link was granted.
        grantedExpiry = askedExpiry()
        encodeConnect(out, start)
    }

    private fun encodeConnect(
        out: WriteBuffer,
        start: SessionStart,
    ) = Mqtt5Connect.encodeInto(
        out,
        ProtocolNameLength.Four,
        ProtocolName.Mqtt,
        ProtocolLevel.V5,
        if (start == SessionStart.Clean) cleanFlags else flags,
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
        idSupport.current =
            if (p.subscriptionIdentifiers == Availability.NotAvailable) SubscriptionIds.Unsupported else SubscriptionIds.Supported
        serverLimits = limitsOf(p)
        responseInformation = p.responseInformation
        grantedExpiry = SessionExpiry.ofSeconds(p.sessionExpiry.fold({ sentProperties.sessionExpiry.fold({ 0L }, { it }) }, { it }))
        // §3.2.2.3.7: the server named a session for a client that gave no name; every later CONNECT asks for that session.
        val assigned = p.assignedClientIdentifier
        if (clientId.isEmpty() && assigned is TextProperty.Present) {
            clientId = assigned.text
            connectBytes = connectSizeOf()
        }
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

    /**
     * Reads the property block §3.3.2.3 in place: each property's identifier names its width, so the walk needs no
     * decoder, and the Subscription Identifier (0x0B, a variable byte integer, repeated) is the only one kept. A block it
     * cannot walk to its end answers [IDS_UNKNOWN] rather than a partial list.
     */
    override fun subscriptionIds(
        input: ReadBuffer,
        view: InboundView,
        into: IntArray,
    ): Int {
        val start = input.position()
        var at = start + view.topicOffset + view.topicLength + (if (view.flags and QOS_BITS != 0) 2 else 0)
        val payloadAt = start + view.payloadOffset
        val length = vbi(input, at, payloadAt)
        if (length < 0) return IDS_UNKNOWN
        at += vbiBytes(length)
        val end = at + length
        if (end > payloadAt) return IDS_UNKNOWN
        var found = 0
        while (at < end) {
            val property = input[at].toInt() and 0xFF
            at++
            when (property) {
                PROP_SUBSCRIPTION_ID -> {
                    val id = vbi(input, at, end)
                    if (id == VBI_TOO_LONG) throw MqttDecodeException(DecodeFailure.InvalidVariableByteInteger(FIELD_ID))
                    if (id < 0) return IDS_UNKNOWN
                    // §3.3.2.3.8: 0 is a Protocol Error. The VBI's four bytes cap the value at 268,435,455 (§3.8.2.1.2).
                    if (id == 0) throw MqttDecodeException(DecodeFailure.InvalidPropertyValue(PROP_SUBSCRIPTION_ID, 0))
                    // More than [into] holds: the walk goes on so a bad one after them is still refused, and the caller matches by topic.
                    if (found < into.size) into[found] = id
                    found++
                    at += vbiBytes(id)
                }
                PROP_PAYLOAD_FORMAT -> at += 1
                PROP_TOPIC_ALIAS -> at += 2
                PROP_MESSAGE_EXPIRY -> at += 4
                PROP_RESPONSE_TOPIC, PROP_CONTENT_TYPE, PROP_CORRELATION_DATA -> {
                    val size = u16(input, at, end)
                    if (size < 0) return IDS_UNKNOWN
                    at += 2 + size
                }
                PROP_USER_PROPERTY -> {
                    val name = u16(input, at, end)
                    if (name < 0) return IDS_UNKNOWN
                    val value = u16(input, at + 2 + name, end)
                    if (value < 0) return IDS_UNKNOWN
                    at += 4 + name + value
                }
                else -> return IDS_UNKNOWN
            }
        }
        return if (at == end && found <= into.size) found else IDS_UNKNOWN
    }

    override fun connectSecrets(
        packet: ReadBuffer,
        from: Int,
        to: Int,
        each: (from: Int, to: Int) -> Unit,
    ) {
        credentialsAtTheEnd(to, username, password, each)
        if (sentProperties.authentication !== Authentication.None) {
            // Fixed header, "MQTT", level, flags, keep alive: then the properties.
            val body = from + 1 + vbiBytes(vbi(packet, from + 1, to))
            authenticationData(packet, body + CONNECT_FIXED, to, each)
        }
    }

    override fun connAckSecrets(
        input: ReadBuffer,
        each: (from: Int, to: Int) -> Unit,
    ) {
        val from = input.position()
        val limit = input.limit()
        val body = from + 1 + vbiBytes(vbi(input, from + 1, limit))
        // Session Present and the reason, then the properties.
        authenticationData(input, body + 2, limit, each)
    }

    /** Tells [each] where the Authentication Data (§3.1.2.11.10) is in the property block at [at]; the packet was decoded or made whole before. */
    private fun authenticationData(
        input: ReadBuffer,
        at: Int,
        limit: Int,
        each: (from: Int, to: Int) -> Unit,
    ) {
        val length = vbi(input, at, limit)
        if (length <= 0) return
        var p = at + vbiBytes(length)
        val end = p + length
        while (p < end) {
            val property = input[p++].toInt() and 0xFF
            p +=
                when (property) {
                    PROP_AUTHENTICATION_DATA -> {
                        val size = u16(input, p, end)
                        each(p + 2, p + 2 + size)
                        2 + size
                    }
                    PROP_USER_PROPERTY -> {
                        val name = u16(input, p, end)
                        4 + name + u16(input, p + 2 + name, end)
                    }
                    in ONE_BYTE -> 1
                    in TWO_BYTES -> 2
                    in FOUR_BYTES -> 4
                    // Every other property of a CONNECT or a CONNACK is text or bytes behind two bytes of length.
                    else -> 2 + u16(input, p, end)
                }
        }
    }

    override fun publishAgain(packet: ReadBuffer): PublishBody {
        peek(packet, Int.MAX_VALUE)
        val parts = PublishParts.of(packet, inbound(packet))
        val w = Mqtt5Publish.head(packet, header).properties(packet)
        val given =
            PublishSettings.None
                .withPayloadFormat(w.payloadFormat)
                .withMessageExpiry(w.messageExpiry)
                .withTopicAlias(w.topicAlias)
                .withResponseTopic(w.responseTopic)
                .withCorrelationData(w.correlationData)
                .withUserProperties(w.userProperties)
                .withContentType(w.contentType)
        return Publish5(parts.topic, parts.payload, parts.retain, given, publishDelivery(packet))
    }

    // The options byte as Subscribe5 saved it, built back into the codec's value.
    @OptIn(MqttCodecInternals::class)
    override fun listAgain(
        type: PacketType,
        filters: List<String>,
        numbers: List<Int>,
    ): ListBody =
        if (type == PacketType.Subscribe) {
            Subscribe5(
                filters.mapIndexed { i, it -> Subscription5(TopicFilter.of(it), SubscriptionOptions.wire(numbers[i + 1])) },
                SubscribeSettings.None,
                numbers[0],
                idSupport,
            )
        } else {
            Unsubscribe5(filters.map { TopicFilter.of(it) }, UserProperties.Empty)
        }

    /** The variable byte integer at [at]; -1 when it runs past [limit], [VBI_TOO_LONG] when it is longer than four bytes (§1.5.5). */
    private fun vbi(
        input: ReadBuffer,
        at: Int,
        limit: Int,
    ): Int {
        var value = 0
        var i = 0
        while (i < 4) {
            if (at + i >= limit) return -1
            val b = input[at + i].toInt()
            value = value or ((b and 0x7F) shl (7 * i))
            if (b and 0x80 == 0) return value
            i++
        }
        return VBI_TOO_LONG
    }

    private fun vbiBytes(value: Int): Int =
        when {
            value < 128 -> 1
            value < 16_384 -> 2
            value < 2_097_152 -> 3
            else -> 4
        }

    /** The big-endian two-byte value at [at], or -1 when it runs past [limit]. */
    private fun u16(
        input: ReadBuffer,
        at: Int,
        limit: Int,
    ): Int = if (at + 2 > limit) -1 else ((input[at].toInt() and 0xFF) shl 8) or (input[at + 1].toInt() and 0xFF)

    private companion object {
        const val QOS_BITS = 0b0110
        const val VBI_TOO_LONG = -2
        val FIELD_ID = WireField.SubscriptionIdentifier
        const val PROP_PAYLOAD_FORMAT = 0x01
        const val PROP_MESSAGE_EXPIRY = 0x02
        const val PROP_CONTENT_TYPE = 0x03
        const val PROP_RESPONSE_TOPIC = 0x08
        const val PROP_CORRELATION_DATA = 0x09
        const val PROP_SUBSCRIPTION_ID = 0x0B
        const val PROP_TOPIC_ALIAS = 0x23
        const val PROP_USER_PROPERTY = 0x26
        const val PROP_AUTHENTICATION_DATA = 0x16

        // The other properties of a CONNECT and a CONNACK by the width of their value (§2.2.2.2).
        val ONE_BYTE = setOf(0x17, 0x19, 0x24, 0x25, 0x28, 0x29, 0x2A)
        val TWO_BYTES = setOf(0x13, 0x21, 0x22)
        val FOUR_BYTES = setOf(0x11, 0x27)

        /** Protocol name, level, flags and keep alive. */
        const val CONNECT_FIXED = 10
    }

    /** §3.2.2.3: every limit the CONNACK puts on this client; an absent property is the specification's default (none). */
    private fun limitsOf(p: ConnAckProperties): LinkLimits {
        var limits = LinkLimits.None.withMaximumQoS(p.maximumQoS).withTopicAliasMaximum(p.topicAliasMaximum.value)
        if (p.retainAvailable == Availability.NotAvailable) limits = limits.withoutRetain()
        if (p.wildcardSubscriptions == Availability.NotAvailable) limits = limits.withoutWildcards()
        if (p.sharedSubscriptions == Availability.NotAvailable) limits = limits.withoutShared()
        return limits.withMaximumPacketSize(p.maximumPacketSize.fold({ 0L }, { it }))
    }

    private fun disconnectOf(reason: DisconnectReason): Mqtt5Disconnect =
        when {
            // §3.14.2.2.2: lowering the expiry to 0 is allowed at DISCONNECT, and makes the server forget the session now.
            reason == ReasonCode.NormalDisconnection && leavesSessionOpen ->
                Mqtt5Disconnect(reason, DisconnectProperties.None.withSessionExpiry(Interval.seconds(0)))
            reason == ReasonCode.NormalDisconnection -> Mqtt5Disconnect.Normal
            else -> Mqtt5Disconnect(reason, DisconnectProperties.None)
        }
}

private const val DOES_NOT_EXPIRE = 0xFFFF_FFFFL

/** A 5.0 PUBLISH to send. Sized (and so checked) when built. */
internal class Publish5(
    private var topic: TopicName,
    private var payload: ReadBuffer,
    retain: Retain,
    properties: PublishSettings,
    delivery: Delivery,
) : PublishBody {
    private var given = properties
    private var properties = wireProperties(properties)

    override var retain: Retain = retain
        private set

    override val payloadBytes: Int get() = payload.remaining()

    override var topicAlias: Int = properties.topicAlias.fold({ 0 }, { it })
        private set

    override var size: Int = Mqtt5Publish.wireSize(delivery, topic.toString(), this.properties, payload.remaining())
        private set

    override var lifetime: Lifetime = lifetimeOf(properties)
        private set

    // The seconds the next write carries; the lifetime itself until the lane says what is left.
    private var left: Lifetime = Lifetime.Forever

    /** This body, now [topic] with [payload] at [delivery]. Checks (and may throw) before changing anything. */
    fun reset(
        topic: TopicName,
        payload: ReadBuffer,
        retain: Retain,
        properties: PublishSettings,
        delivery: Delivery,
    ) {
        // The same block again (a question's, made once for each pooled operation): what it holds may have changed, its shape has not.
        val wire = if (properties === given) this.properties else wireProperties(properties)
        size = Mqtt5Publish.wireSize(delivery, topic.toString(), wire, payload.remaining())
        this.given = properties
        this.properties = wire
        this.topicAlias = properties.topicAlias.fold({ 0 }, { it })
        this.lifetime = lifetimeOf(properties)
        this.left = Lifetime.Forever
        this.topic = topic
        this.payload = payload
        this.retain = retain
    }

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt5Publish.encodeInto(out, delivery, retain, topic.toString(), carried(), payload)

    override fun remaining(seconds: Long) {
        left = Lifetime.seconds(seconds)
    }

    // The properties as written: with the expiry the lane set, when it set one different from the message's own (a message that
    // waited carries what is left of its lifetime; one written at once carries its own, allocating nothing).
    private fun carried(): WirePublishProperties =
        left.fold({ properties }) { now ->
            lifetime.fold({ properties }) { own -> if (own == now) properties else properties.withMessageExpiry(Interval.seconds(now)) }
        }

    private companion object {
        fun lifetimeOf(p: PublishSettings): Lifetime = p.messageExpiry.fold({ Lifetime.Forever }, { Lifetime.seconds(it) })
    }
}

/**
 * A 5.0 SUBSCRIBE to send. With a non-zero [id] and a link whose CONNACK allowed them ([support]), it carries that
 * Subscription Identifier (§3.8.2.1.2); read when written, so one queued before the link is up follows the CONNACK.
 */
internal class Subscribe5(
    subscriptions: List<Subscription5>,
    properties: SubscribeSettings,
    private val id: Int = 0,
    private val support: IdSupport = IdSupport.Never,
) : ListBody {
    private val subscriptions = subscriptions.map { WireSubscription5(it.filter.toString(), it.options) }
    private val plain: WireSubscribeProperties = subscribeProperties(properties)
    private val identified: WireSubscribeProperties =
        if (id == 0) plain else subscribeProperties(properties.withSubscriptionIdentifier(SubscriptionIdentifier.of(id)))
    private val plainSize = Mqtt5Subscribe.wireSize(plain, this.subscriptions)
    private val identifiedSize = if (id == 0) plainSize else Mqtt5Subscribe.wireSize(identified, this.subscriptions)

    private val carries: Boolean get() = id != 0 && support.current == SubscriptionIds.Supported

    override val use: FilterUse =
        subscriptions.fold(FilterUse.Plain) { use, s -> use.and(s.filter) }

    private val asked = subscriptions

    override fun save(
        filter: (String) -> Unit,
        number: (Int) -> Unit,
    ) {
        number(id)
        for (s in asked) {
            filter(s.filter.toString())
            number(s.options.raw)
        }
    }

    override val type: PacketType get() = PacketType.Subscribe
    override val size: Int get() = if (carries) identifiedSize else plainSize

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt5Subscribe.encodeInto(out, PacketId.unchecked(id), if (carries) identified else plain, subscriptions)

    private companion object {
        fun subscribeProperties(properties: SubscribeSettings): WireSubscribeProperties =
            if (properties === SubscribeSettings.None) {
                WireSubscribeProperties.None
            } else {
                WireSubscribeProperties.None
                    .withSubscriptionIdentifier(properties.subscriptionIdentifier)
                    .withUserProperties(properties.userProperties)
            }
    }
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
    override val use: FilterUse get() = FilterUse.Plain
    private val asked = filters

    override fun save(
        filter: (String) -> Unit,
        number: (Int) -> Unit,
    ) {
        for (f in asked) filter(f.toString())
    }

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
        // Each call copies the block: only for what is set.
        var w = WirePublishProperties.None
        if (p.payloadFormat != w.payloadFormat) w = w.withPayloadFormat(p.payloadFormat)
        if (p.messageExpiry != w.messageExpiry) w = w.withMessageExpiry(p.messageExpiry)
        if (p.topicAlias != w.topicAlias) w = w.withTopicAlias(p.topicAlias)
        if (p.responseTopic !== w.responseTopic) w = w.withResponseTopic(p.responseTopic)
        if (p.correlationData !== w.correlationData) w = w.withCorrelationData(p.correlationData)
        if (p.userProperties !== w.userProperties) w = w.withUserProperties(p.userProperties)
        if (p.subscriptionIdentifiers !== w.subscriptionIdentifiers) w = w.withSubscriptionIdentifiers(p.subscriptionIdentifiers)
        if (p.contentType !== w.contentType) w = w.withContentType(p.contentType)
        w
    }

/** 5.0's names for reason bytes: the typed views of §2.4 for each packet. */
private object Reasons5 : Reasons {
    override val successes: Array<WireCode> = arrayOf(ReasonCode.Success, ReasonCode.NoMatchingSubscribers)

    override fun ackReason(code: WireCode): com.ditchoom.mqtt.client.AckReason =
        com.ditchoom.mqtt.client.AckReason
            .given(code)

    override fun answered(raw: Int): WireCode = PubAckReason.of(raw)

    override fun publishRefusal(raw: Int): WireCode = PubAckReason.of(raw)

    override fun subscribeRefusal(raw: Int): WireCode = SubAckReason.of(raw)
}
