@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.BodyReader
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.FixedHeader
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.MqttDecodeException
import com.ditchoom.mqtt.MqttFrames
import com.ditchoom.mqtt.MqttText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.TextKind
import com.ditchoom.mqtt.WireField

/** The hand-written reference encoder, as an extension: the oracle the generated CONNECT is held to. */
fun Mqtt5Connect.wireSize(): Int = MqttFrames.totalBytes(PacketType.Connect, Sizes(this).remaining)

fun Mqtt5Connect.encodeInto(out: WriteBuffer) {
    val sizes = Sizes(this)
    MqttFrames.requireRoom(out, MqttFrames.totalBytes(PacketType.Connect, sizes.remaining))
    MqttFrames.writeHeader(out, 0x10, sizes.remaining.toInt())
    out.writeShort(4)
    out.writeByte('M'.code.toByte())
    out.writeByte('Q'.code.toByte())
    out.writeByte('T'.code.toByte())
    out.writeByte('T'.code.toByte())
    out.writeByte(5)
    out.writeByte(flags().toByte())
    out.writeShort(keepAlive.seconds.toShort())
    PropertyWriter.write(out, sizes.properties) { properties.write(this) }
    MqttText.write(out, clientId, sizes.clientId)
    val w = will
    if (w is Mqtt5Will.Message) {
        PropertyWriter.write(out, sizes.willProperties) { w.properties.write(this) }
        MqttText.write(out, w.topic)
        MqttText.writeBinary(out, w.payload)
    }
    when (val c = credentials) {
        Mqtt5Credentials.None -> Unit
        is Mqtt5Credentials.Username -> MqttText.write(out, c.username, sizes.username)
        is Mqtt5Credentials.Password -> MqttText.writeBinary(out, c.password)
        is Mqtt5Credentials.UsernameAndPassword -> {
            MqttText.write(out, c.username, sizes.username)
            MqttText.writeBinary(out, c.password)
        }
    }
}

/** The automatic policy is written, and read, as the CONNECT of a reconnect: Clean Start = 0. */
private fun Mqtt5Connect.flags(): Int {
    var f = if (sessionPolicy === SessionPolicy.AlwaysClean) 0b10 else 0
    val w = will
    if (w is Mqtt5Will.Message) f = f or 0b100 or (w.qos.level shl 3) or (if (w.retain == Retain.Retained) 0b10_0000 else 0)
    return f or
        when (credentials) {
            Mqtt5Credentials.None -> 0
            is Mqtt5Credentials.Username -> 0b1000_0000
            is Mqtt5Credentials.Password -> 0b0100_0000
            is Mqtt5Credentials.UsernameAndPassword -> 0b1100_0000
        }
}

private class Sizes(
    private val c: Mqtt5Connect,
) {
    val clientId = MqttText.size(c.clientId, WireField.ClientId, TextKind.Plain)
    val properties = PropertyWriter.size { c.properties.write(this) }
    var willProperties = 0
    var willTopic = 0
    var username = 0
    var remaining = 10L + PropertyWriter.blockBytes(properties) + 2 + clientId

    init {
        val w = c.will
        if (w is Mqtt5Will.Message) {
            willProperties = PropertyWriter.size { w.properties.write(this) }
            willTopic = w.topic.utf8Length
            remaining += PropertyWriter.blockBytes(willProperties) + 2 + willTopic + 2 +
                MqttText.binarySize(w.payload, WireField.WillPayload)
        }
        when (val cr = c.credentials) {
            Mqtt5Credentials.None -> Unit
            is Mqtt5Credentials.Username -> {
                username = MqttText.size(cr.username, WireField.Username, TextKind.Plain)
                remaining += 2 + username
            }
            is Mqtt5Credentials.Password -> remaining += 2 + MqttText.binarySize(cr.password, WireField.Password)
            is Mqtt5Credentials.UsernameAndPassword -> {
                username = MqttText.size(cr.username, WireField.Username, TextKind.Plain)
                remaining += 2 + username + 2 + MqttText.binarySize(cr.password, WireField.Password)
            }
        }
    }
}

/**
 * The CONNECT at [input]'s position; the whole packet must be there. Copies binary fields out
 * of the lent bytes. Does not move the position.
 *
 * @throws MqttDecodeException
 */
fun Mqtt5Connect.Companion.decode(
    input: ReadBuffer,
    frame: FixedHeader,
): Mqtt5Connect {
    val start = input.position() + frame.headerBytes
    val end = start + frame.remainingLength
    val r = BodyReader(input, PacketType.Connect, start, end)
    val nameLength = r.short(WireField.ProtocolName)
    if (nameLength != 4 ||
        r.byte(WireField.ProtocolName) != 'M'.code ||
        r.byte(WireField.ProtocolName) != 'Q'.code ||
        r.byte(WireField.ProtocolName) != 'T'.code ||
        r.byte(WireField.ProtocolName) != 'T'.code
    ) {
        throw MqttDecodeException(DecodeFailure.InvalidProtocolName)
    }
    val level = r.byte(WireField.ProtocolLevel)
    if (level != 5) throw MqttDecodeException(DecodeFailure.UnsupportedProtocolLevel(level))
    val flags = r.byte(WireField.ConnectFlags)
    if (flags and 1 != 0) throw MqttDecodeException(DecodeFailure.ReservedBitSet(WireField.ConnectFlags, flags))
    val willFlag = flags and 0b100 != 0
    val willQos = (flags ushr 3) and 0b11
    val willRetain = flags and 0b10_0000 != 0
    if (willQos == 3) throw MqttDecodeException(DecodeFailure.InvalidQoS(WireField.WillQoS))
    if (!willFlag && (willQos != 0 || willRetain)) throw MqttDecodeException(DecodeFailure.WillFlagsWithoutWill)
    val keepAlive = KeepAlive.unchecked(r.short(WireField.KeepAlive))
    val propertySink = ConnectProperties.Sink()
    val propertiesAt = r.at
    val afterProperties =
        context(BufferFactory.Default) { PropertyReader.read(input, start, propertiesAt, end, Host.Connect, propertySink) }
    r.sub(afterProperties - r.at, WireField.PropertyLength)
    val clientId = r.text(WireField.ClientId, TextKind.Plain)
    val will =
        if (willFlag) {
            val willSink = WillProperties.Sink()
            val willAt = r.at
            val afterWill = context(BufferFactory.Default) { PropertyReader.read(input, start, willAt, end, Host.Will, willSink) }
            r.sub(afterWill - r.at, WireField.PropertyLength)
            val topic = r.topicName(WireField.WillTopic)
            Mqtt5Will.Message(
                topic,
                context(BufferFactory.Default) { r.binary(WireField.WillPayload) },
                QoS.ofLevel(willQos),
                if (willRetain) Retain.Retained else Retain.NotRetained,
                if (afterWill == willAt + 1) WillProperties.Default else willSink.build(),
            )
        } else {
            Mqtt5Will.None
        }
    val hasUsername = flags and 0b1000_0000 != 0
    val hasPassword = flags and 0b0100_0000 != 0
    val credentials =
        when {
            hasUsername && hasPassword ->
                Mqtt5Credentials.UsernameAndPassword(
                    r.text(WireField.Username, TextKind.Plain),
                    context(BufferFactory.Default) {
                        r.binary(WireField.Password)
                    },
                )
            hasUsername -> Mqtt5Credentials.Username(r.text(WireField.Username, TextKind.Plain))
            hasPassword -> Mqtt5Credentials.Password(context(BufferFactory.Default) { r.binary(WireField.Password) })
            else -> Mqtt5Credentials.None
        }
    r.expectEnd(WireField.Password)
    val session = if (flags and 0b10 != 0) SessionPolicy.AlwaysClean else SessionPolicy.Automatic
    val properties = if (afterProperties == propertiesAt + 1) ConnectProperties.Default else propertySink.build()
    return Mqtt5Connect(clientId)
        .withKeepAlive(keepAlive)
        .withSessionPolicy(session)
        .withWill(will)
        .withCredentials(credentials)
        .withProperties(properties)
}
