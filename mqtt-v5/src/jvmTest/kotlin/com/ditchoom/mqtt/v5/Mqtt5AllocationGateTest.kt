package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicName
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The common 5.0 paths allocate nothing. Each gate is the least of 8 rounds of 10,000 operations,
 * so a one-off JIT compile request charged to the thread cannot fail it; a per-call allocation can.
 * Run under C2 by `jvmTest` and under C1 only by `jvmTestC1`, where escape analysis does not help.
 */
class Mqtt5AllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

    private fun gate(
        name: String,
        op: () -> Unit,
    ) {
        repeat(20_000) { op() }
        var least = Long.MAX_VALUE
        repeat(8) {
            val before = threads.getCurrentThreadAllocatedBytes()
            for (i in 0 until 10_000) op()
            val after = threads.getCurrentThreadAllocatedBytes()
            least = minOf(least, after - before)
        }
        println("ALLOC $name: least of 8 x 10000 = $least B")
        assertEquals(0L, least, "$name allocated $least B per 10,000 ops")
    }

    @Test
    fun publishDecodeWithoutProperties() {
        val input =
            bufferOf(
                publishBytes(
                    Delivery.atLeastOnce(PacketId.of(5)),
                    Retain.NotRetained,
                    "sensors/a/b",
                    PublishProperties.None,
                    ByteArray(64),
                ),
            )
        gate("PUBLISH QoS1 decode, no properties") {
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            val head = Mqtt5Publish.head(input, frame)
            val d = head.delivery
            sink += d.qos.ordinal + d.fold({ 0 }, { id, _ -> id.value }) + head.retain.ordinal
            sink += head.topicAlias(input).fold({ 0 }, { it })
            sink += head.withTopic(input, { it.fold({ 0 }, { a -> a }) }, { it.utf8Length })
            sink += head.payloadOffset(input) + head.payloadLength(input)
            if (head.properties(input) !== PublishProperties.None) fail()
        }
    }

    @Test
    fun publishDecodeWithTopicAliasOnly() {
        val input =
            bufferOf(
                publishBytes(
                    Delivery.AtMostOnce,
                    Retain.NotRetained,
                    "",
                    PublishProperties.None.withTopicAlias(TopicAlias.of(4)),
                    ByteArray(64),
                ),
            )
        gate("PUBLISH decode, Topic Alias only") {
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            val head = Mqtt5Publish.head(input, frame)
            sink += head.topicAlias(input).fold({ 0 }, { it }) + head.payloadLength(input)
        }
    }

    @Test
    fun pubAckDecode() {
        val input = bufferOf(hex("40 02 00 01"))
        gate("PUBACK decode + properties") {
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            val ack = Mqtt5PubAckKind.PubAck.decode(input, frame)
            sink += ack.packetId.value + ack.reason.raw
            if (Mqtt5PubAckKind.PubAck.properties(input, frame) !== AckProperties.None) fail()
        }
    }

    @Test
    fun pingAndDisconnectDecode() {
        val ping = bufferOf(hex("c0 00"))
        gate("PINGREQ check") {
            Mqtt5Empty.PingReq.check(MqttFrames.peek(ping, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() }))
        }
        val disconnect = bufferOf(hex("e0 00"))
        gate("DISCONNECT E0 00 decode") {
            val frame = MqttFrames.peek(disconnect, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            if (Mqtt5Disconnect.decode(disconnect, frame) !== Mqtt5Disconnect.Normal) fail()
        }
    }

    @Test
    fun encodeIntoAReusedBuffer() {
        val out = BufferFactory.Default.allocate(1024.bytes)
        val payload = bufferOf(ByteArray(64))
        val delivery = Delivery.atLeastOnce(PacketId.of(5))
        val sensors = TopicName.of("sensors/a/b")
        gate("PUBLISH encode, PublishProperties.None") {
            out.position(0)
            Mqtt5Publish.encodeInto(out, delivery, Retain.NotRetained, sensors, PublishProperties.None, payload)
        }
        val aliased = PublishTopic.Aliased(TopicAlias.of(4))
        gate("PUBLISH encode, aliased topic") {
            out.position(0)
            Mqtt5Publish.encodeInto(out, delivery, Retain.NotRetained, aliased, PublishProperties.None, payload)
        }
        val id = PacketId.of(5)
        gate("PUBACK encode, Success + None") {
            out.position(0)
            Mqtt5PubAckKind.PubAck.encodeInto(out, id, ReasonCode.Success, AckProperties.None)
        }
        gate("PINGREQ encode") {
            out.position(0)
            Mqtt5Empty.PingReq.encodeInto(out)
        }
        gate("DISCONNECT Normal encode") {
            out.position(0)
            Mqtt5Disconnect.Normal.encodeInto(out)
        }
    }
}
