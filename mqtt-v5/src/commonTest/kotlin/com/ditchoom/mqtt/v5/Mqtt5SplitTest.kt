package com.ditchoom.mqtt.v5

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttFrames
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.Retain
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class Mqtt5SplitTest {
    @Test
    fun everyPrefixAsksForMoreThanItHas() {
        for (bytes in Mqtt5Samples.all()) {
            val input = bufferOf(bytes)
            for (k in 0 until bytes.size) {
                input.setLimit(k)
                val need =
                    MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold(
                        { fail("ready with $k of ${bytes.size}: ${bytes.toHex()}") },
                        { it },
                    )
                // The dump is made for a failure only: for every prefix of the largest sample it is what this test would spend its time on.
                if (need <= k) fail("need $need at $k of ${bytes.toHex()}")
                assertTrue(need <= bytes.size, "need $need > ${bytes.size}")
            }
            input.setLimit(bytes.size)
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ it }, { fail("need $it") })
            assertContentEquals(bytes, encodeAny(decodeAt(input, frame)))
        }
    }

    @Test
    fun offeringWhatIsAskedReachesTheWholePacket() {
        for (bytes in Mqtt5Samples.all()) {
            val input = bufferOf(bytes)
            var offered = 0
            var asks = 0
            while (true) {
                input.setLimit(offered)
                val need = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ -1 }, { it })
                if (need < 0) break
                assertTrue(need > offered)
                offered = need
                asks++
            }
            assertEquals(bytes.size, offered)
            assertTrue(asks <= 6, "asks $asks for ${bytes.size} B")
        }
    }

    @Test
    fun publishHeadWorksWithOnlyItsHead() {
        val payload = ByteArray(5000) { it.toByte() }
        val cases =
            listOf(
                publishBytes(Delivery.atLeastOnce(PacketId.of(77)), Retain.Retained, "s/t/u", Mqtt5Samples.fullPublishProperties, payload),
                publishBytes(Delivery.AtMostOnce, Retain.NotRetained, "", PublishProperties.None.withTopicAlias(TopicAlias.of(9)), payload),
                publishBytes(Delivery.exactlyOnce(PacketId.of(1)), Retain.NotRetained, "a", PublishProperties.None, payload),
            )
        for (bytes in cases) {
            val input = bufferOf(bytes)
            var offered = 0
            while (true) {
                input.setLimit(offered)
                val n = MqttFrames.peekHeader(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ -1 }, { it })
                if (n < 0) break
                assertTrue(n > offered)
                offered = n
            }
            val header = MqttFrames.peekHeader(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ it }, { fail("need $it") })
            assertEquals(PacketType.Publish, header.type)
            var asked = Mqtt5Publish.headBytes(input, header)
            var steps = 0
            while (asked > input.limit()) {
                assertTrue(asked > input.limit())
                input.setLimit(asked)
                asked = Mqtt5Publish.headBytes(input, header)
                steps++
            }
            assertTrue(steps <= 4, "steps $steps")
            assertTrue(asked < bytes.size - payload.size + 1, "head $asked of ${bytes.size}")
            input.setLimit(asked)
            val head = Mqtt5Publish.head(input, header)
            assertEquals(asked, head.payloadOffset(input))
            assertEquals(payload.size, head.payloadLength(input))
            val partial =
                PublishView(
                    head.delivery,
                    head.retain,
                    head.withTopic(input, { "" }, { it.toString() }),
                    head.properties(input),
                    ByteArray(0),
                )
            input.setLimit(bytes.size)
            val whole = decodeAny(bytes) as PublishView
            assertEquals(whole.delivery, partial.delivery)
            assertEquals(whole.retain, partial.retain)
            assertEquals(whole.topic, partial.topic)
            assertEquals(whole.properties.toString(), partial.properties.toString())
            assertEquals(head.topicAlias(input), whole.properties.topicAlias)
            assertContentEquals(payload, whole.payload)
        }
    }

    @Test
    fun headBytesAtEveryPrefixNeverOverAsks() {
        val bytes =
            publishBytes(Delivery.atLeastOnce(PacketId.of(3)), Retain.NotRetained, "abc", Mqtt5Samples.fullPublishProperties, ByteArray(64))
        val input = bufferOf(bytes)
        val header = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ it }, { fail() })
        val full = Mqtt5Publish.headBytes(input, header)
        for (k in header.headerBytes until full) {
            input.setLimit(k)
            val asked = Mqtt5Publish.headBytes(input, header)
            assertTrue(asked > k && asked <= full, "asked $asked at $k (head $full)")
        }
    }

    @Test
    fun twoPacketsBackToBack() {
        val all = Mqtt5Samples.all()
        for (i in all.indices) {
            val a = all[i]
            val b = all[(i + 1) % all.size]
            val input = bufferOf(a + b)
            for (k in 0 until a.size + b.size) {
                input.position(0)
                input.setLimit(k)
                val first = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE)
                assertEquals(k >= a.size, first.fold({ true }, { false }), "first at $k")
                if (k >= a.size) {
                    input.position(a.size)
                    val need = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ fail("second ready at $k") }, { it })
                    assertTrue(need > k - a.size)
                }
            }
            input.position(0)
            input.setLimit(a.size + b.size)
            val f1 = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ it }, { fail() })
            assertContentEquals(a, encodeAny(decodeAt(input, f1)))
            assertEquals(0, input.position())
            input.position(f1.totalBytes)
            val f2 = MqttFrames.peek(input, ProtocolVersion.V5, Int.MAX_VALUE).fold({ it }, { fail() })
            assertContentEquals(b, encodeAny(decodeAt(input, f2)))
            assertEquals(a.size, input.position())
        }
    }
}
