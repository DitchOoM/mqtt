package com.ditchoom.mqtt.wire.fuzz

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.wire.FixedHeader
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.v5.bufferOf
import com.ditchoom.mqtt.wire.Mqtt311AckKind
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt311EmptyKind
import com.ditchoom.mqtt.wire.Mqtt311Frames
import com.ditchoom.mqtt.wire.Mqtt311Publish
import com.ditchoom.mqtt.wire.Mqtt311SubAck
import com.ditchoom.mqtt.wire.Mqtt5Auth
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Disconnect
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.mqtt.wire.Mqtt5PingKind
import com.ditchoom.mqtt.wire.Mqtt5PubAckKind
import com.ditchoom.mqtt.wire.Mqtt5PubRelKind
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.Mqtt5SubAck
import com.ditchoom.mqtt.wire.Mqtt5UnsubAck

/**
 * The generated decoders the client reads server packets with, as fuzz targets. A target takes arbitrary bytes, makes the
 * whole packet of its type of them (the first byte's low nibble is the fixed header's flags, the rest the body, the
 * remaining length computed), runs the decoder the machine runs (frame peek, then the packet's decode and every accessor
 * on the lent bytes), and holds one rule: a refusal is an [MqttDecodeException]; anything else thrown, a changed
 * position, or a hang is a finding.
 */
internal object DecoderTargets {
    const val LIMIT: Int = 1 shl 20

    /** A packet of [type] (the high nibble) with [data]'s first byte's low nibble as flags and the rest as the body. */
    fun packet(
        type: Int,
        data: ByteArray,
    ): ByteArray {
        if (data.isEmpty()) return byteArrayOf((type shl 4).toByte(), 0)
        val flags = data[0].toInt() and 0x0F
        val body = data.copyOfRange(1, minOf(data.size, 1 + LIMIT))
        val length = ByteArray(4)
        var n = 0
        var left = body.size
        do {
            var b = left and 0x7F
            left = left ushr 7
            if (left > 0) b = b or 0x80
            length[n++] = b.toByte()
        } while (left > 0)
        return byteArrayOf(((type shl 4) or flags).toByte()) + length.copyOf(n) + body
    }

    private inline fun run(
        bytes: ByteArray,
        peek: (ReadBuffer) -> FramePeek,
        decode: (ReadBuffer, FixedHeader) -> Unit,
    ) {
        val input = bufferOf(bytes)
        try {
            val frame = peek(input).fold({ it }, { return })
            decode(input, frame)
            check(input.position() == 0) { "a decoder moved the position" }
        } catch (_: MqttDecodeException) {
            // A typed refusal: the one way a decoder says no.
        }
    }

    private fun v5(
        bytes: ByteArray,
        decode: (ReadBuffer, FixedHeader) -> Unit,
    ) = run(bytes, { Mqtt5Frames.peek(it, LIMIT) }, decode)

    private fun v311(
        bytes: ByteArray,
        decode: (ReadBuffer, FixedHeader) -> Unit,
    ) = run(bytes, { Mqtt311Frames.peek(it, LIMIT) }, decode)

    fun v5ConnAck(data: ByteArray) =
        v5(packet(2, data)) { input, frame ->
            val ack = Mqtt5ConnAck.decode(input, frame)
            ack.toString()
        }

    fun v5Publish(data: ByteArray) =
        v5(packet(3, data)) { input, frame ->
            val head = Mqtt5Publish.head(input, frame)
            head.topic(input)
            head.withTopic(input) { it.remaining() }
            head.topicAlias(input)
            head.properties(input).toString()
            head.withPayload(input) { it.remaining() }
            head.payloadOffset(input)
        }

    fun v5PubAckFamily(data: ByteArray) {
        for (type in 4..7) {
            v5(packet(type, data)) { input, frame ->
                if (type <= 5) {
                    val kind = if (type == 4) Mqtt5PubAckKind.PubAck else Mqtt5PubAckKind.PubRec
                    kind.decode(input, frame)
                    kind.properties(input, frame).toString()
                } else {
                    val kind = if (type == 6) Mqtt5PubRelKind.PubRel else Mqtt5PubRelKind.PubComp
                    kind.decode(input, frame)
                    kind.properties(input, frame).toString()
                }
            }
        }
    }

    fun v5SubAck(data: ByteArray) = v5(packet(9, data)) { input, frame -> Mqtt5SubAck.decode(input, frame).toString() }

    fun v5UnsubAck(data: ByteArray) = v5(packet(11, data)) { input, frame -> Mqtt5UnsubAck.decode(input, frame).toString() }

    fun v5PingResp(data: ByteArray) = v5(packet(13, data)) { input, frame -> Mqtt5PingKind.PingResp.decode(input, frame) }

    fun v5Disconnect(data: ByteArray) = v5(packet(14, data)) { input, frame -> Mqtt5Disconnect.decode(input, frame).toString() }

    fun v5Auth(data: ByteArray) = v5(packet(15, data)) { input, frame -> Mqtt5Auth.decode(input, frame).toString() }

    fun v311ConnAck(data: ByteArray) = v311(packet(2, data)) { input, frame -> Mqtt311ConnAck.decode(input, frame).toString() }

    fun v311Publish(data: ByteArray) =
        v311(packet(3, data)) { input, frame ->
            val head = Mqtt311Publish.head(input, frame)
            head.topic(input)
            head.withTopic(input) { it.remaining() }
            head.withPayload(input) { it.remaining() }
            head.payloadOffset(input)
        }

    /** PUBACK, PUBREC, PUBREL, PUBCOMP and UNSUBACK: a packet identifier and nothing else. */
    fun v311Acks(data: ByteArray) {
        for (kind in Mqtt311AckKind.entries) {
            v311(packet(kind.type.nibble, data)) { input, frame -> kind.decode(input, frame) }
        }
    }

    fun v311SubAck(data: ByteArray) = v311(packet(9, data)) { input, frame -> Mqtt311SubAck.decode(input, frame).toString() }

    fun v311PingResp(data: ByteArray) = v311(packet(13, data)) { input, frame -> Mqtt311EmptyKind.PingResp.decode(input, frame) }
}
