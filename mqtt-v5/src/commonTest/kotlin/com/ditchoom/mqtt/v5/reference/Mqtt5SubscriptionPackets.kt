@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.core.BodyReader
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.EncodeRefusal
import com.ditchoom.mqtt.core.FixedHeader
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttEncodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.MqttText
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.WireField

/** A 5.0 SUBSCRIBE (§3.8): an identifier, properties and at least one subscription. */
class Mqtt5Subscribe private constructor(
    val packetId: PacketId,
    val subscriptions: List<Mqtt5Subscription>,
    val properties: SubscribeProperties,
) {
    constructor(packetId: PacketId, subscriptions: List<Mqtt5Subscription>) : this(packetId, subscriptions, SubscribeProperties.None)

    fun withProperties(v: SubscribeProperties) = Mqtt5Subscribe(packetId, subscriptions, v)

    /** @throws MqttEncodeException */
    fun wireSize(): Int = MqttFrames.totalBytes(PacketType.Subscribe, sizes().last().toLong())

    /** @throws MqttEncodeException; nothing is written then. */
    fun encodeInto(out: WriteBuffer) {
        val sizes = sizes()
        val remaining = sizes.last()
        MqttFrames.requireRoom(out, MqttFrames.totalBytes(PacketType.Subscribe, remaining.toLong()))
        MqttFrames.writeHeader(out, 0x82, remaining)
        out.writeShort(packetId.value.toShort())
        PropertyWriter.write(out, sizes[subscriptions.size]) { properties.write(this) }
        for (i in subscriptions.indices) {
            MqttText.write(out, subscriptions[i].filter)
            out.writeByte(subscriptions[i].options.raw.toByte())
        }
    }

    /** UTF-8 size per filter, the property content, then the remaining length. */
    private fun sizes(): IntArray {
        if (subscriptions.isEmpty()) throw MqttEncodeException(EncodeRefusal.EmptyList(PacketType.Subscribe))
        val n = subscriptions.size
        val sizes = IntArray(n + 2)
        val content = PropertyWriter.size { properties.write(this) }
        sizes[n] = content
        var remaining = 2L + PropertyWriter.blockBytes(content)
        for (i in 0 until n) {
            val s = subscriptions[i]
            sizes[i] = s.filter.utf8Length
            if (s.options.localDelivery == LocalDelivery.NoLocal && s.filter.isShared) {
                throw MqttEncodeException(EncodeRefusal.NoLocalOnSharedSubscription)
            }
            remaining += 3 + sizes[i]
        }
        MqttFrames.totalBytes(PacketType.Subscribe, remaining)
        sizes[n + 1] = remaining.toInt()
        return sizes
    }

    override fun toString(): String = "Mqtt5Subscribe(${packetId.value}, $subscriptions, $properties)"

    companion object {
        /** @throws MqttDecodeException */
        fun decode(
            input: ReadBuffer,
            frame: FixedHeader,
        ): Mqtt5Subscribe {
            val r = body(input, frame, PacketType.Subscribe)
            val id = packetIdOf(r)
            val sink = SubscribeProperties.Sink()
            skipTo(
                r,
                context(
                    BufferFactory.Default,
                ) { PropertyReader.read(input, r.end - frame.remainingLength, r.at, r.end, Host.Subscribe, sink) },
            )
            val list = ArrayList<Mqtt5Subscription>()
            while (r.left > 0) {
                val filter = r.topicFilter(WireField.TopicFilter)
                val options = r.byte(WireField.SubscriptionOptions)
                if (options and 0b1100_0000 != 0) {
                    throw MqttDecodeException(DecodeFailure.ReservedBitSet(WireField.SubscriptionOptions, options))
                }
                if (options and 0b11 == 3) throw MqttDecodeException(DecodeFailure.InvalidQoS(WireField.SubscriptionOptions))
                if ((options ushr 4) and 0b11 == 3) throw MqttDecodeException(DecodeFailure.InvalidRetainHandling)
                if (options and 0b100 != 0 && filter.isShared) throw MqttDecodeException(DecodeFailure.NoLocalOnSharedSubscription)
                list.add(Mqtt5Subscription(filter, SubscriptionOptions.wire(options)))
            }
            if (list.isEmpty()) throw MqttDecodeException(DecodeFailure.EmptyList(PacketType.Subscribe))
            return Mqtt5Subscribe(id, list, sink.build())
        }
    }
}

/** A 5.0 SUBACK (§3.9): one reason per subscription, in order. */
class Mqtt5SubAck private constructor(
    val packetId: PacketId,
    val reasons: List<SubAckReason>,
    val properties: AckProperties,
) {
    constructor(packetId: PacketId, reasons: List<SubAckReason>) : this(packetId, reasons, AckProperties.None)

    fun withProperties(v: AckProperties) = Mqtt5SubAck(packetId, reasons, v)

    fun wireSize(): Int = ListAck.wireSize(PacketType.SubAck, reasons, properties)

    fun encodeInto(out: WriteBuffer) = ListAck.encode(out, PacketType.SubAck, 0x90, packetId, reasons, properties)

    override fun toString(): String = "Mqtt5SubAck(${packetId.value}, $reasons, $properties)"

    companion object {
        /** @throws MqttDecodeException */
        fun decode(
            input: ReadBuffer,
            frame: FixedHeader,
        ): Mqtt5SubAck {
            val r = body(input, frame, PacketType.SubAck)
            val id = packetIdOf(r)
            val sink = CommonSink()
            skipTo(
                r,
                context(
                    BufferFactory.Default,
                ) { PropertyReader.read(input, r.end - frame.remainingLength, r.at, r.end, Host.SubAck, sink) },
            )
            if (r.left == 0) throw MqttDecodeException(DecodeFailure.EmptyList(PacketType.SubAck))
            val reasons = ArrayList<SubAckReason>(r.left)
            while (r.left > 0) reasons.add(SubAckReason.of(r.byte(WireField.ReasonCode)))
            return Mqtt5SubAck(id, reasons, AckProperties.of(sink))
        }
    }
}

/** A 5.0 UNSUBSCRIBE (§3.10): an identifier, user properties and at least one topic filter. */
class Mqtt5Unsubscribe private constructor(
    val packetId: PacketId,
    val filters: List<TopicFilter>,
    val userProperties: UserProperties,
) {
    constructor(packetId: PacketId, filters: List<TopicFilter>) : this(packetId, filters, UserProperties.Empty)

    fun withUserProperties(v: UserProperties) = Mqtt5Unsubscribe(packetId, filters, v)

    /** @throws MqttEncodeException */
    fun wireSize(): Int = MqttFrames.totalBytes(PacketType.Unsubscribe, sizes().last().toLong())

    /** @throws MqttEncodeException; nothing is written then. */
    fun encodeInto(out: WriteBuffer) {
        val sizes = sizes()
        val remaining = sizes.last()
        MqttFrames.requireRoom(out, MqttFrames.totalBytes(PacketType.Unsubscribe, remaining.toLong()))
        MqttFrames.writeHeader(out, 0xA2, remaining)
        out.writeShort(packetId.value.toShort())
        PropertyWriter.write(out, sizes[filters.size]) { user(userProperties) }
        for (i in filters.indices) MqttText.write(out, filters[i])
    }

    private fun sizes(): IntArray {
        if (filters.isEmpty()) throw MqttEncodeException(EncodeRefusal.EmptyList(PacketType.Unsubscribe))
        val n = filters.size
        val sizes = IntArray(n + 2)
        val content = PropertyWriter.size { user(userProperties) }
        sizes[n] = content
        var remaining = 2L + PropertyWriter.blockBytes(content)
        for (i in 0 until n) {
            sizes[i] = filters[i].utf8Length
            remaining += 2 + sizes[i]
        }
        MqttFrames.totalBytes(PacketType.Unsubscribe, remaining)
        sizes[n + 1] = remaining.toInt()
        return sizes
    }

    override fun toString(): String = "Mqtt5Unsubscribe(${packetId.value}, $filters, $userProperties)"

    companion object {
        /** @throws MqttDecodeException */
        fun decode(
            input: ReadBuffer,
            frame: FixedHeader,
        ): Mqtt5Unsubscribe {
            val r = body(input, frame, PacketType.Unsubscribe)
            val id = packetIdOf(r)
            val sink = CommonSink()
            skipTo(
                r,
                context(
                    BufferFactory.Default,
                ) { PropertyReader.read(input, r.end - frame.remainingLength, r.at, r.end, Host.Unsubscribe, sink) },
            )
            val list = ArrayList<TopicFilter>()
            while (r.left > 0) list.add(r.topicFilter(WireField.TopicFilter))
            if (list.isEmpty()) throw MqttDecodeException(DecodeFailure.EmptyList(PacketType.Unsubscribe))
            return Mqtt5Unsubscribe(id, list, sink.userProperties())
        }
    }
}

/** A 5.0 UNSUBACK (§3.11): one reason per topic filter, in order. */
class Mqtt5UnsubAck private constructor(
    val packetId: PacketId,
    val reasons: List<UnsubAckReason>,
    val properties: AckProperties,
) {
    constructor(packetId: PacketId, reasons: List<UnsubAckReason>) : this(packetId, reasons, AckProperties.None)

    fun withProperties(v: AckProperties) = Mqtt5UnsubAck(packetId, reasons, v)

    fun wireSize(): Int = ListAck.wireSize(PacketType.UnsubAck, reasons, properties)

    fun encodeInto(out: WriteBuffer) = ListAck.encode(out, PacketType.UnsubAck, 0xB0, packetId, reasons, properties)

    override fun toString(): String = "Mqtt5UnsubAck(${packetId.value}, $reasons, $properties)"

    companion object {
        /** @throws MqttDecodeException */
        fun decode(
            input: ReadBuffer,
            frame: FixedHeader,
        ): Mqtt5UnsubAck {
            val r = body(input, frame, PacketType.UnsubAck)
            val id = packetIdOf(r)
            val sink = CommonSink()
            skipTo(
                r,
                context(
                    BufferFactory.Default,
                ) { PropertyReader.read(input, r.end - frame.remainingLength, r.at, r.end, Host.UnsubAck, sink) },
            )
            if (r.left == 0) throw MqttDecodeException(DecodeFailure.EmptyList(PacketType.UnsubAck))
            val reasons = ArrayList<UnsubAckReason>(r.left)
            while (r.left > 0) reasons.add(UnsubAckReason.of(r.byte(WireField.ReasonCode)))
            return Mqtt5UnsubAck(id, reasons, AckProperties.of(sink))
        }
    }
}

private object ListAck {
    fun wireSize(
        type: PacketType,
        reasons: List<ReasonCode>,
        properties: AckProperties,
    ): Int = MqttFrames.totalBytes(type, remaining(type, reasons, PropertyWriter.size { properties.write(this) }))

    fun encode(
        out: WriteBuffer,
        type: PacketType,
        firstByte: Int,
        id: PacketId,
        reasons: List<ReasonCode>,
        properties: AckProperties,
    ) {
        val content = PropertyWriter.size { properties.write(this) }
        val remaining = remaining(type, reasons, content)
        MqttFrames.requireRoom(out, MqttFrames.totalBytes(type, remaining))
        MqttFrames.writeHeader(out, firstByte, remaining.toInt())
        out.writeShort(id.value.toShort())
        PropertyWriter.write(out, content) { properties.write(this) }
        for (reason in reasons) out.writeByte(reason.raw.toByte())
    }

    private fun remaining(
        type: PacketType,
        reasons: List<ReasonCode>,
        content: Int,
    ): Long {
        if (reasons.isEmpty()) throw MqttEncodeException(EncodeRefusal.EmptyList(type))
        return 2L + PropertyWriter.blockBytes(content) + reasons.size
    }
}

private fun body(
    input: ReadBuffer,
    frame: FixedHeader,
    type: PacketType,
): BodyReader {
    val start = input.position() + frame.headerBytes
    return BodyReader(input, type, start, start + frame.remainingLength)
}

private fun packetIdOf(r: BodyReader): PacketId {
    val id = r.short(WireField.PacketIdentifier)
    if (id == 0) throw MqttDecodeException(DecodeFailure.ZeroPacketId(r.type))
    return PacketId.unchecked(id)
}

private fun skipTo(
    r: BodyReader,
    index: Int,
) {
    r.sub(index - r.at, WireField.PropertyLength)
}
