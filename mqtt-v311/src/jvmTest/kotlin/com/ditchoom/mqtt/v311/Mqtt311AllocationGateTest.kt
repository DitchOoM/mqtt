package com.ditchoom.mqtt.v311

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.TopicName
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The hot 3.1.1 packets decode and encode without allocating. Each gate warms up, then measures
 * 8 rounds of 10 000 operations and asserts the cheapest round allocated 0 bytes (a JIT compile
 * request can charge one round a few bytes). Run again under C1 only by `:mqtt-v311:jvmTestC1`.
 */
class Mqtt311AllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

    private inline fun minRoundBytes(op: () -> Unit): Long {
        repeat(50_000) { op() }
        var min = Long.MAX_VALUE
        repeat(8) {
            val before = threads.currentThreadAllocatedBytes
            repeat(10_000) { op() }
            min = minOf(min, threads.currentThreadAllocatedBytes - before)
        }
        println("${Thread.currentThread().stackTrace[1].methodName}: min round $min B / 10000 ops (sink $sink)")
        return min
    }

    private fun packet(bytes: ByteArray): ReadBuffer {
        val b = BufferFactory.Default.allocate(bytes.size.bytes)
        b.writeBytes(bytes, 0, bytes.size)
        b.resetForRead()
        return b
    }

    private val publish =
        run {
            val out = writable(64)
            Mqtt311Publish.encodeInto(
                out,
                Delivery.atLeastOnce(
                    PacketId.of(42),
                ),
                Retain.NotRetained,
                TopicName.of("sensors/7/temp"),
                packet(
                    ByteArray(16) {
                        it.toByte()
                    },
                ),
            )
            packet(out.written())
        }

    @Test
    fun publishDecode() {
        val input = publish
        val bytes =
            minRoundBytes {
                input.position(0)
                MqttFrames.peek(input, ProtocolVersion.V311, 1 shl 20).fold(
                    ready = { frame ->
                        val head = Mqtt311Publish.head(input, frame)
                        sink += head.delivery.qos.level + head.retain.ordinal + head.payloadLength
                        sink += head.delivery.fold({ 0 }, { id, _ -> id.value })
                        sink += head.withTopic(input) { it.utf8Length }
                        sink += head.withPayload(input) { it.readByte() }
                        input.position(input.position() + frame.totalBytes)
                    },
                    needAtLeast = { sink -= it },
                )
            }
        assertEquals(0, bytes)
    }

    @Test
    fun pubAckDecode() {
        val input = packet(hex("40020102"))
        val bytes =
            minRoundBytes {
                input.position(0)
                MqttFrames.peek(input, ProtocolVersion.V311, 1 shl 20).fold({ sink += Mqtt311Ack.PubAck.decode(input, it).value }, {
                    sink -=
                        it
                })
            }
        assertEquals(0, bytes)
    }

    @Test
    fun pingReqCheck() {
        val input = packet(hex("c000"))
        val bytes =
            minRoundBytes {
                input.position(0)
                MqttFrames.peek(input, ProtocolVersion.V311, 1 shl 20).fold({ Mqtt311Empty.PingReq.check(it) }, { sink -= it })
            }
        assertEquals(0, bytes)
    }

    @Test
    fun connAckDecode() {
        val input = packet(hex("20020100"))
        val bytes =
            minRoundBytes {
                input.position(0)
                MqttFrames.peek(input, ProtocolVersion.V311, 1 shl 20).fold(
                    { sink += Mqtt311ConnAck.decode(input, it).returnCode.raw + Mqtt311ConnAck.decode(input, it).sessionPresent.ordinal },
                    { sink -= it },
                )
            }
        assertEquals(0, bytes)
    }

    @Test
    fun encodes() {
        val out = BufferFactory.Default.allocate(256.bytes)
        val topic = TopicName.of("sensors/7/temp")
        val payload = packet(ByteArray(16) { it.toByte() })
        val delivery = Delivery.atLeastOnce(PacketId.of(42))
        val id = PacketId.of(7)
        val connAck = Mqtt311ConnAck.accepted(SessionPresent.Present)
        val bytes =
            minRoundBytes {
                out.resetForWrite()
                Mqtt311Publish.encodeInto(out, delivery, Retain.NotRetained, topic, payload)
                Mqtt311Ack.PubAck.encodeInto(out, id)
                Mqtt311Empty.PingReq.encodeInto(out)
                connAck.encodeInto(out)
                sink += out.position()
            }
        assertEquals(0, bytes)
    }
}
