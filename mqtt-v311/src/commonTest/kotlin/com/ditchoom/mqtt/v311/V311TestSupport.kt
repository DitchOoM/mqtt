package com.ditchoom.mqtt.v311

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.EncodeRefusal
import com.ditchoom.mqtt.core.FixedHeader
import com.ditchoom.mqtt.core.FramePeek
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttEncodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

fun hex(s: String): ByteArray {
    val clean = s.filter { !it.isWhitespace() }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

fun bufferOf(bytes: ByteArray): ReadBuffer {
    val b = BufferFactory.Default.allocate(bytes.size.bytes)
    b.writeBytes(bytes, 0, bytes.size)
    b.resetForRead()
    return b
}

fun writable(size: Int): PlatformBuffer = BufferFactory.Default.allocate(size.bytes)

fun PlatformBuffer.written(): ByteArray {
    resetForRead()
    return readByteArray(remaining())
}

fun FramePeek.need(): Int = fold({ -1 }, { it })

fun FramePeek.ready(): FixedHeader = fold({ it }, { error("not ready: needs $it") })

fun peek(input: ReadBuffer): FramePeek = MqttFrames.peek(input, ProtocolVersion.V311, Int.MAX_VALUE)

inline fun <reified F : DecodeFailure> assertDecodeFails(block: () -> Unit): F {
    val e = assertFailsWith<MqttDecodeException> { block() }
    return assertIs<F>(e.failure)
}

inline fun <reified R : EncodeRefusal> assertEncodeRefused(block: () -> Unit): R {
    val e = assertFailsWith<MqttEncodeException> { block() }
    return assertIs<R>(e.refusal)
}

fun assertBytes(
    expected: ByteArray,
    actual: ByteArray,
    message: String? = null,
) = assertEquals(expected.toHex(), actual.toHex(), message)

/** Encodes with a buffer of exactly [size] bytes and checks the encoder filled it. */
fun encoded(
    size: Int,
    encode: (PlatformBuffer) -> Unit,
): ByteArray {
    val out = writable(size)
    encode(out)
    assertEquals(size, out.position(), "wireSize agrees with bytes written")
    return out.written()
}

/**
 * Decodes the one whole packet at [input]'s position by dispatching on its type, then encodes
 * what was decoded again. Leaves the position at the packet's end. The canonical round trip:
 * decoded packets have no equals, so equality is "the same bytes again".
 */
fun reencodeNext(input: ReadBuffer): ByteArray {
    val frame = peek(input).ready()
    val start = input.position()
    val bytes =
        when (frame.type) {
            PacketType.Connect -> Mqtt311Connect.decode(input, frame).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
            PacketType.ConnAck -> Mqtt311ConnAck.decode(input, frame).let { p -> encoded(Mqtt311ConnAck.WIRE_SIZE) { p.encodeInto(it) } }
            PacketType.Publish -> {
                val head = Mqtt311Publish.head(input, frame)
                val topic = head.withTopic(input) { it.owned() }
                val payload = head.withPayload(input) { p -> bufferOf(p.readByteArray(p.remaining())) }
                encoded(Mqtt311Publish.wireSize(head.delivery, topic, payload.remaining())) {
                    Mqtt311Publish.encodeInto(it, head.delivery, head.retain, topic, payload)
                }
            }
            PacketType.PubAck -> ack(Mqtt311Ack.PubAck, input, frame)
            PacketType.PubRec -> ack(Mqtt311Ack.PubRec, input, frame)
            PacketType.PubRel -> ack(Mqtt311Ack.PubRel, input, frame)
            PacketType.PubComp -> ack(Mqtt311Ack.PubComp, input, frame)
            PacketType.UnsubAck -> ack(Mqtt311Ack.UnsubAck, input, frame)
            PacketType.Subscribe -> Mqtt311Subscribe.decode(input, frame).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
            PacketType.SubAck -> Mqtt311SubAck.decode(input, frame).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
            PacketType.Unsubscribe -> Mqtt311Unsubscribe.decode(input, frame).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
            PacketType.PingReq -> empty(Mqtt311Empty.PingReq, frame)
            PacketType.PingResp -> empty(Mqtt311Empty.PingResp, frame)
            PacketType.Disconnect -> empty(Mqtt311Empty.Disconnect, frame)
            PacketType.Auth -> error("AUTH is reserved on 3.1.1; peek refuses it")
        }
    assertEquals(start, input.position(), "decoders do not move the position")
    input.position(start + frame.totalBytes)
    return bytes
}

private fun ack(
    ack: Mqtt311Ack,
    input: ReadBuffer,
    frame: FixedHeader,
): ByteArray {
    val id = ack.decode(input, frame)
    return encoded(Mqtt311Ack.WIRE_SIZE) { ack.encodeInto(it, id) }
}

private fun empty(
    packet: Mqtt311Empty,
    frame: FixedHeader,
): ByteArray {
    packet.check(frame)
    return encoded(Mqtt311Empty.WIRE_SIZE) { packet.encodeInto(it) }
}

fun reencode(bytes: ByteArray): ByteArray = reencodeNext(bufferOf(bytes))
