@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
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
import com.ditchoom.mqtt.client.ConnectRefused
import com.ditchoom.mqtt.client.ConnectRefusedForNow
import com.ditchoom.mqtt.v311.ConnectReturnCode
import com.ditchoom.mqtt.v311.Mqtt311Credentials
import com.ditchoom.mqtt.v311.Mqtt311Will
import com.ditchoom.mqtt.v311.SubAckReturnCode
import com.ditchoom.mqtt.wire.Connect311Flags
import com.ditchoom.mqtt.wire.Mqtt311AckKind
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt311Connect
import com.ditchoom.mqtt.wire.Mqtt311EmptyKind
import com.ditchoom.mqtt.wire.Mqtt311Frames
import com.ditchoom.mqtt.wire.Mqtt311Publish
import com.ditchoom.mqtt.wire.Mqtt311SubAck
import com.ditchoom.mqtt.wire.Mqtt311Subscribe
import com.ditchoom.mqtt.wire.Mqtt311TopicFilter
import com.ditchoom.mqtt.wire.Mqtt311Unsubscribe
import com.ditchoom.mqtt.wire.ProtocolLevel311
import com.ditchoom.mqtt.wire.ProtocolName
import com.ditchoom.mqtt.wire.ProtocolNameLength
import com.ditchoom.mqtt.wire.RequestedQoS
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode
import com.ditchoom.mqtt.v311.Mqtt311Connect as Connect311
import com.ditchoom.mqtt.v311.Mqtt311Subscription as Subscription311
import com.ditchoom.mqtt.wire.Mqtt311Subscription as WireSubscription311

/**
 * MQTT 3.1.1 over the generated codecs. 3.1.1 carries no codes on DISCONNECT, so its end code is [Unit]. Messages
 * past [inboundWindow] wait in the store (§5.1, decision 32).
 */
internal class Wire311(
    connect: Connect311,
    override val inboundWindow: Int,
    lives: StateLives = StateLives.WithClient,
) : GeneratedWire<Unit>(ProtocolVersion.V311) {
    override val reasons: Reasons = Reasons311

    override val keepAliveSeconds: Int = connect.keepAlive.seconds
    private val keepAlive = connect.keepAlive
    private val clientId = connect.clientId
    private val username: TextProperty =
        when (val c = connect.credentials) {
            Mqtt311Credentials.None -> TextProperty.Absent
            is Mqtt311Credentials.Username -> TextProperty.Present(c.username)
            is Mqtt311Credentials.UsernameAndPassword -> TextProperty.Present(c.username)
        }
    private val password: BinaryProperty =
        when (val c = connect.credentials) {
            Mqtt311Credentials.None, is Mqtt311Credentials.Username -> BinaryProperty.Absent
            is Mqtt311Credentials.UsernameAndPassword -> BinaryProperty.Present(c.password)
        }

    // A server refuses Clean Session = 0 from a client without a name (section 3.1.3.1): such a client is always clean, whatever was asked.
    private val policy = if (connect.clientId.isEmpty()) SessionPolicy.AlwaysClean else connect.sessionPolicy

    // 3.1.1 has only the Clean Session flag, and a clean session ends with its connection. So the default asks for Clean Session = 0
    // from the first connect (the first outage must keep the session) and wipes what an earlier process left behind when the CONNACK
    // shows it (Session Present = 1 while this client holds nothing); close() then makes the broker forget with a short clean connect.
    private val automatic = policy === SessionPolicy.Automatic

    private val kept = connectOf(SessionStart.Resume, connect.will)

    // Under the default a clean CONNECT only wipes: it is not the client's own connection, so it carries no Will a break would publish.
    private val clean = connectOf(SessionStart.Clean, if (automatic) Mqtt311Will.None else connect.will)

    /** What one CONNECT of this client says of the session and the Will, and its size. */
    private class Asks(
        val flags: Connect311Flags,
        val willTopic: TextProperty,
        val willPayload: BinaryProperty,
        val size: Int,
    )

    private fun connectOf(
        start: SessionStart,
        will: Mqtt311Will,
    ): Asks {
        val topic: TextProperty
        val payload: BinaryProperty
        val flags: Connect311Flags
        when (will) {
            Mqtt311Will.None -> {
                topic = TextProperty.Absent
                payload = BinaryProperty.Absent
                flags = Connect311Flags.of(start, topic, QoS.AtMostOnce, Retain.NotRetained, username, password)
            }
            is Mqtt311Will.Message -> {
                topic = TextProperty.Present(will.topic.toString())
                payload = BinaryProperty.Present(will.payload)
                flags = Connect311Flags.of(start, topic, will.qos, will.retain, username, password)
            }
        }
        return Asks(flags, topic, payload, Mqtt311Connect.wireSize(flags, clientId, topic, payload, username, password))
    }

    private fun asks(start: SessionStart): Asks = if (start == SessionStart.Clean) clean else kept

    override val pastWindow: PastWindow get() = PastWindow.Held

    override fun frame(
        input: ReadBuffer,
        maxBytes: Int,
    ): FramePeek = Mqtt311Frames.peek(input, maxBytes)

    override fun frameHeader(input: ReadBuffer): FramePeek = Mqtt311Frames.peekHeader(input, Int.MAX_VALUE)

    override fun message(nibble: Int): PacketType = Mqtt311Frames.message(nibble)

    override fun connectSize(start: SessionStart): Int = asks(start).size

    override val firstStart: SessionStart = if (policy === SessionPolicy.AlwaysClean) SessionStart.Clean else SessionStart.Resume

    override val laterStart: SessionStart get() = firstStart

    override val forgetting: Forgetting = if (automatic && lives == StateLives.WithClient) Forgetting.ByCleanConnect else Forgetting.Never

    // 3.1.1 has no expiry to lower: its session ends with a CONNECT of the same client id and Clean Session = 1 (§3.1.2.4, [MQTT-3.1.2-6]).
    override val endsSessionBy: Forgetting get() = Forgetting.ByCleanConnect

    override val afterViolation: AfterViolation get() = AfterViolation.JustClose

    override val staleSession: StaleSession =
        when (policy) {
            SessionPolicy.Automatic -> StaleSession.Wiped
            // With a store this client keeps its half of the session, and an empty one holds none: the identifiers the server still
            // holds would swallow new messages ([MQTT-4.1.0-1]: both sides store the session as long as it lasts).
            SessionPolicy.AlwaysResume -> if (lives == StateLives.InStore) StaleSession.Wiped else StaleSession.TakenOver
            SessionPolicy.AlwaysClean -> StaleSession.Refused
        }

    // Clean Session = 1 ends the session with its connection (section 3.1.2.4).
    override fun outlivesLink(start: SessionStart): Boolean = start == SessionStart.Resume

    override fun writeConnect(
        out: WriteBuffer,
        start: SessionStart,
    ) {
        val asks = asks(start)
        Mqtt311Connect.encodeInto(
            out,
            ProtocolNameLength.Four,
            ProtocolName.Mqtt,
            ProtocolLevel311.V311,
            asks.flags,
            keepAlive,
            clientId,
            asks.willTopic,
            asks.willPayload,
            username,
            password,
        )
    }

    override fun connAck(input: ReadBuffer): ConnAckView {
        val ack = Mqtt311ConnAck.decode(input, header)
        return ConnAckView.of(ack.returnCode.raw, ack.sessionPresent == SessionPresent.Present, MAX_IDS, -1)
    }

    override fun refusal(reason: Int): Failure =
        ConnectReturnCode.of(reason).let { if (it == ConnectReturnCode.ServerUnavailable) ConnectRefusedForNow(it) else ConnectRefused(it) }

    override fun publishDelivery(input: ReadBuffer): Delivery = Mqtt311Publish.head(input, header).delivery

    override fun inbound(input: ReadBuffer): InboundView {
        val frame = Mqtt311Frames.peek(input, Int.MAX_VALUE).fold({ it }, { throw IllegalStateException("not a whole PUBLISH") })
        val head = Mqtt311Publish.head(input, frame)
        return InboundView.of(frame.flags, frame.headerBytes + 2, head.topicLength, head.payloadOffset(input))
    }

    override fun stored(packet: PlatformBuffer): StoredPublish = StoredPublish(packet, inbound(packet), 0, StoredPublish.ExpiryAt.Nowhere)

    override fun ack(input: ReadBuffer): AckView = AckView(ackKind(header.typeNibble).decode(input, header).packetId.value)

    override fun listAck(input: ReadBuffer): ListAckView =
        if (header.typeNibble == PacketType.UnsubAck.nibble) {
            ListAckView(
                Mqtt311AckKind.UnsubAck
                    .decode(input, header)
                    .packetId.value,
                NoCodes,
            )
        } else {
            val ack = Mqtt311SubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.returnCodes.size) { ack.returnCodes[it].raw })
        }

    override fun definedListCode(
        type: PacketType,
        raw: Int,
    ): Boolean = type == PacketType.UnsubAck || raw == 0 || raw == 1 || raw == 2 || raw == 0x80

    override fun checkEmpty() {
        Mqtt311EmptyKind.PingResp.decode(packet, header)
    }

    override fun disconnect(input: ReadBuffer): End {
        Mqtt311EmptyKind.Disconnect.decode(input, header)
        return End.PeerFinished
    }

    override fun ackSize(reason: Int): Int = Mqtt311AckKind.PubAck.wireSize()

    override fun writeAck(
        out: WriteBuffer,
        type: PacketType,
        id: Int,
        reason: Int,
    ) = ackKind(type.nibble).encodeInto(out, PacketId.unchecked(id))

    override fun writePingRequest(out: WriteBuffer) = Mqtt311EmptyKind.PingReq.encodeInto(out)

    override fun disconnectSize(
        reason: Unit,
        session: SessionWord,
    ): Int = Mqtt311EmptyKind.Disconnect.wireSize()

    override fun writeDisconnect(
        out: WriteBuffer,
        reason: Unit,
        session: SessionWord,
    ) = Mqtt311EmptyKind.Disconnect.encodeInto(out)

    override val normal: Unit get() = Unit

    override fun violation(failure: DecodeFailure) = Unit

    override val protocolError: Unit get() = Unit

    override val windowExceeded: Unit get() = Unit

    override val topicAliasMaximum: Int get() = 0

    override fun topicAlias(input: ReadBuffer): Int = 0

    override val subscriptionIds: SubscriptionIds get() = SubscriptionIds.Unsupported

    override val serverLimits: LinkLimits get() = LinkLimits.None

    override fun subscriptionIds(
        input: ReadBuffer,
        view: InboundView,
        into: IntArray,
    ): Int = 0

    override val topicAliasInvalid: Unit get() = Unit

    /** PUBACK, PUBREC, PUBREL or PUBCOMP by type nibble; the machine routes only those here. */
    private fun ackKind(nibble: Int): Mqtt311AckKind =
        when (nibble) {
            4 -> Mqtt311AckKind.PubAck
            5 -> Mqtt311AckKind.PubRec
            6 -> Mqtt311AckKind.PubRel
            else -> Mqtt311AckKind.PubComp
        }

    private companion object {
        const val MAX_IDS = 0xFFFF
        val NoCodes = IntArray(0)
    }
}

/** A 3.1.1 PUBLISH to send. Sized (and so checked) when built or [reset]; a pooled op resets its one body per use. */
internal class Publish311(
    private var topic: TopicName,
    private var payload: ReadBuffer,
    retain: Retain,
    delivery: Delivery,
) : HeadedBody {
    private var sizedAs = delivery

    override var retain: Retain = retain
        private set

    override var size: Int = Mqtt311Publish.wireSize(delivery, topic.toString(), payload.remaining())
        private set

    override val topicAlias: Int get() = 0

    override var payloadBytes: Int = payload.remaining()
        private set

    override val emptySize: Int get() = emptySize(topic, sizedAs)

    override val lifetime: Lifetime get() = Lifetime.Forever

    override fun remaining(seconds: Long) = Unit

    /** This body, now [topic] with [payload] at [delivery]. Checks (and may throw) before changing anything. */
    fun reset(
        topic: TopicName,
        payload: ReadBuffer,
        retain: Retain,
        delivery: Delivery,
    ) {
        size = Mqtt311Publish.wireSize(delivery, topic.toString(), payload.remaining())
        this.topic = topic
        this.payload = payload
        this.payloadBytes = payload.remaining()
        this.sizedAs = delivery
        this.retain = retain
    }

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt311Publish.encodeInto(out, delivery, retain, topic.toString(), payload)

    override fun writeEmpty(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt311Publish.encodeInto(out, delivery, retain, topic.toString(), ReadBuffer.EMPTY_BUFFER)

    companion object {
        fun emptySize(
            topic: TopicName,
            delivery: Delivery,
        ): Int = Mqtt311Publish.wireSize(delivery, topic.toString(), 0)
    }
}

/** A 3.1.1 SUBSCRIBE to send. */
internal class Subscribe311(
    subscriptions: List<Subscription311>,
) : ListBody {
    private val subscriptions = subscriptions.map { WireSubscription311(it.filter.toString(), RequestedQoS(it.qos)) }

    override val type: PacketType get() = PacketType.Subscribe
    override val size: Int = Mqtt311Subscribe.wireSize(this.subscriptions)
    override val use: FilterUse get() = FilterUse.Plain

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt311Subscribe.encodeInto(out, PacketId.unchecked(id), subscriptions)
}

/** A 3.1.1 UNSUBSCRIBE to send. */
internal class Unsubscribe311(
    filters: List<TopicFilter>,
) : ListBody {
    // The generated wire model carries text; the filters are valid, so this converts and cannot refuse.
    private val filters = filters.map { Mqtt311TopicFilter(it.toString()) }

    override val type: PacketType get() = PacketType.Unsubscribe
    override val size: Int = Mqtt311Unsubscribe(PacketId.of(1), this.filters).wireSize()
    override val use: FilterUse get() = FilterUse.Plain

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt311Unsubscribe(PacketId.unchecked(id), filters).encodeInto(out)
}

/** 3.1.1's names for reason bytes: a PUBACK carries none, a SUBACK entry is a return code. */
private object Reasons311 : Reasons {
    override val successes: Array<WireCode> = arrayOf(MqttCode.Success)

    override fun ackReason(code: WireCode): com.ditchoom.mqtt.client.AckReason = com.ditchoom.mqtt.client.AckReason.NoCode

    override fun answered(raw: Int): WireCode = MqttCode.Unnamed(raw)

    override fun publishRefusal(raw: Int): WireCode = MqttCode.Unnamed(raw)

    override fun subscribeRefusal(raw: Int): WireCode = SubAckReturnCode.of(raw)
}
