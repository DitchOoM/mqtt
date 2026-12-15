@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v311

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.core.BodyReader
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.FixedHeader
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.MqttText
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionStart
import com.ditchoom.mqtt.core.TextKind
import com.ditchoom.mqtt.core.WireField

/** The hand-written reference encoder, as an extension: the oracle the generated CONNECT is held to. */
fun Mqtt311Connect.wireSize(): Int = MqttFrames.totalBytes(PacketType.Connect, Sizes(this).remaining)

fun Mqtt311Connect.encodeInto(out: WriteBuffer) {
    val sizes = Sizes(this)
    val total = MqttFrames.totalBytes(PacketType.Connect, sizes.remaining)
    MqttFrames.requireRoom(out, total)
    MqttFrames.writeHeader(out, PacketType.Connect.nibble shl 4, sizes.remaining.toInt())
    out.writeShort(4)
    out.writeByte('M'.code.toByte())
    out.writeByte('Q'.code.toByte())
    out.writeByte('T'.code.toByte())
    out.writeByte('T'.code.toByte())
    out.writeByte(4)
    out.writeByte(flags().toByte())
    out.writeShort(keepAlive.seconds.toShort())
    MqttText.write(out, clientId, sizes.clientId)
    val w = will
    if (w is Mqtt311Will.Message) {
        MqttText.write(out, w.topic)
        MqttText.writeBinary(out, w.payload)
    }
    when (val c = credentials) {
        Mqtt311Credentials.None -> Unit
        is Mqtt311Credentials.Username -> MqttText.write(out, c.username, sizes.username)
        is Mqtt311Credentials.UsernameAndPassword -> {
            MqttText.write(out, c.username, sizes.username)
            MqttText.writeBinary(out, c.password)
        }
    }
}

private fun Mqtt311Connect.flags(): Int {
    var f = if (sessionStart == SessionStart.Clean) 0b10 else 0
    val w = will
    if (w is Mqtt311Will.Message) {
        f = f or 0b100 or (w.qos.level shl 3) or (if (w.retain == Retain.Retained) 0b10_0000 else 0)
    }
    f =
        f or
        when (credentials) {
            Mqtt311Credentials.None -> 0
            is Mqtt311Credentials.Username -> 0b1000_0000
            is Mqtt311Credentials.UsernameAndPassword -> 0b1100_0000
        }
    return f
}

private class Sizes(
    private val c: Mqtt311Connect,
) {
    val clientId = MqttText.size(c.clientId, WireField.ClientId, TextKind.Plain)
    var willTopic = 0
    var username = 0
    var remaining = 10L + 2 + clientId

    init {
        val w = c.will
        if (w is Mqtt311Will.Message) {
            willTopic = w.topic.utf8Length
            remaining += 2 + willTopic + 2 + MqttText.binarySize(w.payload, WireField.WillPayload)
        }
        when (val cr = c.credentials) {
            Mqtt311Credentials.None -> Unit
            is Mqtt311Credentials.Username -> {
                username = MqttText.size(cr.username, WireField.Username, TextKind.Plain)
                remaining += 2 + username
            }
            is Mqtt311Credentials.UsernameAndPassword -> {
                username = MqttText.size(cr.username, WireField.Username, TextKind.Plain)
                remaining += 2 + username + 2 + MqttText.binarySize(cr.password, WireField.Password)
            }
        }
    }
}

/**
 * The CONNECT at [input]'s position; the whole packet must be there. Copies the will
 * payload and password out of the lent bytes. Does not move the position.
 *
 * @throws MqttDecodeException
 */
fun Mqtt311Connect.Companion.decode(
    input: ReadBuffer,
    frame: FixedHeader,
): Mqtt311Connect {
    val start = input.position() + frame.headerBytes
    val r = BodyReader(input, PacketType.Connect, start, start + frame.remainingLength)
    readProtocolName(r)
    val level = r.byte(WireField.ProtocolLevel)
    if (level != 4) throw MqttDecodeException(DecodeFailure.UnsupportedProtocolLevel(level))
    val flags = r.byte(WireField.ConnectFlags)
    if (flags and 1 != 0) throw MqttDecodeException(DecodeFailure.ReservedBitSet(WireField.ConnectFlags, flags))
    val willFlag = flags and 0b100 != 0
    val willQos = (flags ushr 3) and 0b11
    val willRetain = flags and 0b10_0000 != 0
    if (willQos == 3) throw MqttDecodeException(DecodeFailure.InvalidQoS(WireField.WillQoS))
    if (!willFlag && (willQos != 0 || willRetain)) throw MqttDecodeException(DecodeFailure.WillFlagsWithoutWill)
    val hasUsername = flags and 0b1000_0000 != 0
    val hasPassword = flags and 0b0100_0000 != 0
    if (hasPassword && !hasUsername) throw MqttDecodeException(DecodeFailure.PasswordWithoutUsername)
    val keepAlive = KeepAlive.unchecked(r.short(WireField.KeepAlive))
    val clientId = r.text(WireField.ClientId, TextKind.Plain)
    val will =
        if (willFlag) {
            val topic = r.topicName(WireField.WillTopic)
            Mqtt311Will.Message(
                topic,
                context(BufferFactory.Default) { r.binary(WireField.WillPayload) },
                QoS.ofLevel(willQos),
                if (willRetain) Retain.Retained else Retain.NotRetained,
            )
        } else {
            Mqtt311Will.None
        }
    val credentials =
        when {
            hasPassword ->
                Mqtt311Credentials.UsernameAndPassword(
                    r.text(WireField.Username, TextKind.Plain),
                    context(BufferFactory.Default) { r.binary(WireField.Password) },
                )
            hasUsername -> Mqtt311Credentials.Username(r.text(WireField.Username, TextKind.Plain))
            else -> Mqtt311Credentials.None
        }
    r.expectEnd(WireField.Password)
    val session = if (flags and 0b10 != 0) SessionStart.Clean else SessionStart.Resume
    return Mqtt311Connect(clientId)
        .withKeepAlive(keepAlive)
        .withSessionStart(session)
        .withWill(will)
        .withCredentials(credentials)
}

private fun readProtocolName(r: BodyReader) {
    val length = r.short(WireField.ProtocolName)
    if (length != 4) throw MqttDecodeException(DecodeFailure.InvalidProtocolName)
    if (r.byte(WireField.ProtocolName) != 'M'.code ||
        r.byte(WireField.ProtocolName) != 'Q'.code ||
        r.byte(WireField.ProtocolName) != 'T'.code ||
        r.byte(WireField.ProtocolName) != 'T'.code
    ) {
        throw MqttDecodeException(DecodeFailure.InvalidProtocolName)
    }
}
