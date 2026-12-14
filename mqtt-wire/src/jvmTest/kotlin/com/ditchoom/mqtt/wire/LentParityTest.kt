package com.ditchoom.mqtt.wire

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.text.readString
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.EncodeRefusal
import com.ditchoom.mqtt.core.InvalidTopic
import com.ditchoom.mqtt.core.MqttEncodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TextProblem
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.core.TopicProblem
import com.ditchoom.mqtt.core.WireField
import com.ditchoom.mqtt.v5.BinaryProperty
import com.ditchoom.mqtt.v5.Mqtt5Samples
import com.ditchoom.mqtt.v5.Mqtt5SeedCorpus
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.TextProperty
import com.ditchoom.mqtt.v5.TopicAlias
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.mqtt.v5.bufferOf
import com.ditchoom.mqtt.v5.bytesOf
import com.ditchoom.mqtt.v5.hex
import com.ditchoom.mqtt.v5.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import com.ditchoom.mqtt.v5.AckProperties as OracleAckProperties
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind as OracleAckKind
import com.ditchoom.mqtt.v5.Mqtt5Publish as OraclePublish
import com.ditchoom.mqtt.v5.PublishProperties as OraclePublishProperties
import com.ditchoom.mqtt.wire.AckProperties as GenAckProperties
import com.ditchoom.mqtt.wire.PublishProperties as GenPublishProperties

/** The generated MQTT 5.0 codecs against the hand-written ones: same values, same bytes, same failures. */
class LentParityTest {
    private val samples: List<ByteArray> =
        Mqtt5Samples.all().filter { (it[0].toInt() and 0xFF) ushr 4 in generatedTypes } +
            Mqtt5SeedCorpus.packets.map { hex(it) }.filter { (it[0].toInt() and 0xFF) ushr 4 in generatedTypes }

    @Test
    fun everySampleDecodesToTheSameValuesAndReencodesToTheSameBytes() {
        assertTrue(samples.size > 20, "only ${samples.size} samples")
        for (bytes in samples) {
            val oracle = oracleOutcome(bytes)
            assertTrue(oracle.endsWith(bytes.toHex()), "oracle is not canonical for ${bytes.toHex()}: $oracle")
            assertEquals(oracle, generatedOutcome(bytes), bytes.toHex())
        }
    }

    @Test
    fun everySplitOffsetAsksForTheSameBytes() {
        for (bytes in samples) {
            for (n in 0..bytes.size) {
                val cut = bytes.copyOf(n)
                assertEquals(oracleOutcome(cut), generatedOutcome(cut), "first $n of ${bytes.toHex()}")
                val oracleInput = bufferOf(cut)
                val genInput = bufferOf(cut)
                if (oracleInput.firstNibble() != 3) continue
                val oracleHead =
                    MqttFrames.peekHeader(oracleInput, ProtocolVersion.V5, LIMIT).fold(
                        { "head ${OraclePublish.headBytes(oracleInput, it)}" },
                        { "need $it" },
                    )
                val genHead =
                    Mqtt5Frames.peekHeader(genInput, LIMIT).fold(
                        { "head ${Mqtt5Publish.headBytes(genInput, it)}" },
                        { "need $it" },
                    )
                assertEquals(oracleHead, genHead, "headBytes at $n of ${bytes.toHex()}")
            }
        }
    }

    @Test
    fun aFrameLargerThanTheLimitIsRefusedFromItsHeader() {
        val bytes = hex("30 ff ff 03")
        val oracle =
            try {
                MqttFrames.peekHeader(bufferOf(bytes), ProtocolVersion.V5, 1024).toString()
            } catch (e: com.ditchoom.mqtt.core.MqttDecodeException) {
                "fail ${e.failure}"
            }
        assertTrue(oracle.startsWith("fail"), oracle)
        assertEquals(oracle, generatedFailure(bytes, 1024))
    }

    private fun generatedFailure(
        bytes: ByteArray,
        limit: Int,
    ): String =
        try {
            Mqtt5Frames.peekHeader(bufferOf(bytes), limit).toString()
        } catch (e: com.ditchoom.mqtt.core.MqttDecodeException) {
            "fail ${e.failure}"
        }

    @Test
    fun encodeRefusalsMatchAndWriteNothing() {
        val d = Delivery.atLeastOnce(PacketId.of(1))
        val oracleCases =
            listOf<(com.ditchoom.buffer.PlatformBuffer) -> Unit>(
                {
                    OraclePublish.encodeInto(
                        it,
                        d,
                        Retain.NotRetained,
                        TopicName.of("a/b"),
                        OraclePublishProperties.None,
                        bufferOf(ByteArray(100)),
                    )
                },
                {
                    OraclePublish.encodeInto(
                        it,
                        d,
                        Retain.NotRetained,
                        TopicName.of("a"),
                        OraclePublishProperties.None.withUserProperties(UserProperties.of("n\u0000", "v")),
                        bufferOf(ByteArray(1)),
                    )
                },
                {
                    OraclePublish.encodeInto(
                        it,
                        d,
                        Retain.NotRetained,
                        TopicName.of("a"),
                        OraclePublishProperties.None.withResponseTopic(TextProperty.Present("r/#")),
                        bufferOf(ByteArray(1)),
                    )
                },
                {
                    OracleAckKind.PubAck.encodeInto(
                        it,
                        PacketId.of(1),
                        ReasonCode.QuotaExceeded,
                        OracleAckProperties.None.withReasonString(TextProperty.Present("x".repeat(70_000))),
                    )
                },
            )
        val genCases =
            listOf<(com.ditchoom.buffer.PlatformBuffer) -> Unit>(
                { Mqtt5Publish.encodeInto(it, d, Retain.NotRetained, "a/b", GenPublishProperties.None, bufferOf(ByteArray(100))) },
                {
                    Mqtt5Publish.encodeInto(
                        it,
                        d,
                        Retain.NotRetained,
                        "a",
                        GenPublishProperties.None.withUserProperties(UserProperties.of("n\u0000", "v")),
                        bufferOf(ByteArray(1)),
                    )
                },
                {
                    Mqtt5Publish.encodeInto(
                        it,
                        d,
                        Retain.NotRetained,
                        "a",
                        GenPublishProperties.None.withResponseTopic(TextProperty.Present("r/#")),
                        bufferOf(ByteArray(1)),
                    )
                },
                {
                    Mqtt5PubAckKind.PubAck.encodeInto(
                        it,
                        PacketId.of(1),
                        ReasonCode.QuotaExceeded,
                        GenAckProperties.None.withReasonString(TextProperty.Present("x".repeat(70_000))),
                    )
                },
            )
        for (k in oracleCases.indices) {
            assertEquals(refusal(oracleCases[k]), refusal(genCases[k]), "case $k")
        }
    }

    @Test
    fun theGeneratedEncoderRefusesEveryTopicTheTypesRefuse() {
        val d = Delivery.atLeastOnce(PacketId.of(1))
        val cases =
            listOf(
                "a/+" to (TopicProblem.WildcardInName to TextProblem.WildcardInTopicName),
                "a\u0000" to (TopicProblem.NullCharacter to TextProblem.NullCharacter),
                "" to (TopicProblem.Empty to TextProblem.Empty),
                "a\uD800" to (TopicProblem.IllFormedUtf8 to TextProblem.IllFormed),
            )
        for ((text, expected) in cases) {
            val (problem, onWire) = expected
            assertEquals(problem, TopicName.parse(text).fold({ error("accepted $text") }, { (it as InvalidTopic).problem }), text)
            val out = BufferFactory.Default.allocate(64.bytes)
            val refused =
                assertFailsWith<MqttEncodeException> {
                    Mqtt5Publish.encodeInto(out, d, Retain.NotRetained, text, GenPublishProperties.None, bufferOf(ByteArray(1)))
                }
            assertEquals(EncodeRefusal.InvalidText(WireField.TopicName, onWire).toString(), refused.refusal.toString(), text)
            assertEquals(0, out.position())
        }
    }

    private fun refusal(encode: (com.ditchoom.buffer.PlatformBuffer) -> Unit): String {
        val out = BufferFactory.Default.allocate(64.bytes)
        return try {
            encode(out)
            "wrote ${out.position()}"
        } catch (e: MqttEncodeException) {
            "${e.refusal} wrote ${out.position()}"
        }
    }

    @Test
    fun headAccessorsMatchWithoutCopying() {
        val props =
            OraclePublishProperties.None
                .withTopicAlias(TopicAlias.of(9))
                .withCorrelationData(BinaryProperty.Present(bytesOf("cid")))
        val bytes =
            com.ditchoom.mqtt.v5.publishBytes(
                Delivery.exactlyOnce(PacketId.of(77)).redelivered(),
                Retain.Retained,
                "s/x",
                props,
                "payload".encodeToByteArray(),
            )
        val input = bufferOf(bytes)
        val frame = Mqtt5Frames.peek(input, LIMIT).fold({ it }, { error("need $it") })
        val head = Mqtt5Publish.head(input, frame)
        assertEquals(Delivery.exactlyOnce(PacketId.of(77)).redelivered(), head.delivery)
        assertEquals(Retain.Retained, head.retain)
        assertEquals(3, head.topicLength)
        assertEquals("s/x", head.withTopic(input) { it.readString(it.remaining(), Charset.UTF8) })
        assertEquals(TopicAlias.of(9), head.topicAlias(input))
        assertEquals(7, head.payloadLength(input))
        assertEquals(0, input.position())
    }
}
