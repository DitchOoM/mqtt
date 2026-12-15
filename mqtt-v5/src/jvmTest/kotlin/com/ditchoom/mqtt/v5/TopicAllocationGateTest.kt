package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.EncodedTopic
import com.ditchoom.mqtt.core.LentTopicName
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Decode, validate and route a received PUBLISH on the lent topic allocates nothing. Each gate is the least of 8 rounds
 * of 10,000 messages, so a one-off JIT compile request charged to the thread cannot fail it; a per-message allocation
 * can. Run under C2 by `jvmTest` and under C1 only by `jvmTestC1`.
 */
class TopicAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

    // What a connection routes by: each subscription's bytes, encoded once into the connection's memory.
    private val exact = context(BufferFactory.Default) { Array(100) { EncodedTopic.encode(TopicName.of("sensors/room$it/temperature")) } }
    private val wildcards =
        context(BufferFactory.Default) {
            Array(20) { EncodedTopic.encode(TopicFilter.of(if (it % 2 == 0) "alerts/zone$it/#" else "metrics/+/host$it/cpu")) }
        }

    // 3 hit an exact subscription, 1 a wildcard, 1 nothing; the loop rotates through them
    private val frames: Array<ReadBuffer> =
        arrayOf(
            "sensors/room7/temperature",
            "sensors/room93/temperature",
            "sensors/room50/temperature",
            "alerts/zone4/fire/floor2",
            "unrouted/é/日本",
        ).map { frame(it) }.toTypedArray()

    private fun frame(topic: String): ReadBuffer {
        val payload = BufferFactory.Default.allocate(64.bytes)
        payload.fill(7)
        payload.resetForRead()
        val delivery = Delivery.atLeastOnce(PacketId.of(5))
        val name = TopicName.of(topic)
        val size = Mqtt5Publish.wireSize(delivery, name, PublishProperties.None, 64)
        val out = BufferFactory.Default.allocate(size.bytes)
        Mqtt5Publish.encodeInto(out, delivery, Retain.NotRetained, name, PublishProperties.None, payload)
        out.resetForRead()
        return out
    }

    private val hitsExact = IntArray(exact.size)
    private val hitsWild = IntArray(wildcards.size)

    /** The batch route: one lease check around each pass over the subscriptions. */
    private fun routeBatch(lent: LentTopicName): Int = lent.equalAll(exact, hitsExact) + lent.matchAll(wildcards, hitsWild)

    private fun route(lent: LentTopicName): Int {
        var hits = 0
        val hash = lent.hash()
        for (name in exact) if (name.hashCode() == hash && lent.contentEquals(name)) hits++
        for (filter in wildcards) if (lent.matches(filter)) hits++
        return hits
    }

    private inline fun gate(
        name: String,
        op: (Int) -> Unit,
    ) {
        repeat(20_000) { op(it) }
        var least = Long.MAX_VALUE
        repeat(8) {
            val before = threads.getCurrentThreadAllocatedBytes()
            for (i in 0 until 10_000) op(i)
            val after = threads.getCurrentThreadAllocatedBytes()
            least = minOf(least, after - before)
        }
        println("ALLOC $name: least of 8 x 10000 = $least B")
        assertEquals(0L, least, "$name allocated $least B per 10,000 messages")
    }

    @Test
    fun decodeValidateAndRouteALentTopicAllocatesNothing() {
        gate("PUBLISH QoS1: decode + validate + route over 100 exact + 20 wildcard") { i ->
            val input = frames[i % frames.size]
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            val head = Mqtt5Publish.head(input, frame)
            sink += head.withTopic(input, { fail("aliased") }) { route(it) }
        }
        assertTrue(sink > 0)
    }

    @Test
    fun decodeValidateAndBatchRouteALentTopicAllocatesNothing() {
        gate("PUBLISH QoS1: decode + validate + batch route over 100 exact + 20 wildcard") { i ->
            val input = frames[i % frames.size]
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
            val head = Mqtt5Publish.head(input, frame)
            sink += head.withTopic(input, { fail("aliased") }) { routeBatch(it) }
        }
        assertTrue(sink > 0)
    }

    @Test
    fun theRoutingAnswersAreWhatTheSubscriptionsSay() {
        val answers =
            frames.map { input ->
                val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
                Mqtt5Publish.head(input, frame).withTopic(input, { fail("aliased") }) { route(it) }
            }
        assertEquals(listOf(1, 1, 1, 1, 0), answers)
        assertEquals(
            answers,
            frames.map { input ->
                val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { fail() })
                Mqtt5Publish.head(input, frame).withTopic(input, { fail("aliased") }) { routeBatch(it) }
            },
        )
    }
}
