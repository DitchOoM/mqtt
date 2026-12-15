@file:OptIn(MqttCodecInternals::class)

package bench

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.Mqtt5Frames
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.infra.Blackhole
import com.ditchoom.mqtt.v5.AckProperties as HandAckProperties
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind as HandPubAckKind
import com.ditchoom.mqtt.v5.Mqtt5Publish as HandPublish
import com.ditchoom.mqtt.v5.PublishProperties as HandPublishProperties
import com.ditchoom.mqtt.wire.AckProperties as GenAckProperties
import com.ditchoom.mqtt.wire.Mqtt5PubAckKind as GenPubAckKind
import com.ditchoom.mqtt.wire.Mqtt5Publish as GenPublish
import com.ditchoom.mqtt.wire.PublishProperties as GenPublishProperties

/**
 * On JDK 21+ the buffer users get from buffer's multi-release jar is FFM-backed. A jar that lost `Multi-Release` loads the
 * JDK 8 classes instead, whose direct buffer has no address there: every writeString then took a 56 B fallback.
 */
internal fun checkUsersBuffer(buffer: PlatformBuffer) =
    check(Runtime.version().feature() < 21 || buffer.javaClass.simpleName == "FfmAutoBuffer") {
        "${buffer.javaClass.name} on JDK ${Runtime.version().feature()}: the JMH jar is not multi-release"
    }

/**
 * MQTT 5.0 PUBLISH, QoS 1, topic "sensors/room-1/temperature", no properties: what the machine does with one. Decode =
 * peek the frame, read the head, then the delivery, the topic's length and the payload's; encode = write the whole
 * packet into a reused buffer. The same bytes for both codecs (checked in setup).
 */
@State(Scope.Thread)
open class PublishBenchmark {
    @Param("16", "1024")
    var payloadBytes: Int = 0

    private lateinit var publish: PlatformBuffer
    private lateinit var payload: PlatformBuffer
    private lateinit var out: PlatformBuffer
    private val delivery = Delivery.atLeastOnce(PacketId.of(7))

    @Setup
    fun setUp() {
        payload = BufferFactory.Default.allocate(payloadBytes.bytes)
        repeat(payloadBytes) { payload.writeByte(it.toByte()) }
        payload.resetForRead()
        out = BufferFactory.Default.allocate((payloadBytes + 256).bytes)
        publish = BufferFactory.Default.allocate((payloadBytes + 256).bytes)
        HandPublish.encodeInto(publish, delivery, Retain.NotRetained, TOPIC_NAME, HandPublishProperties.None, payload)
        publish.resetForRead()
        check(encodedGenerated() == encodedHandWritten()) { "the codecs disagree on the bytes" }
        checkUsersBuffer(out)
    }

    private fun encodedGenerated(): List<Byte> {
        out.resetForWrite()
        GenPublish.encodeInto(out, delivery, Retain.NotRetained, TOPIC, GenPublishProperties.None, payload)
        return bytes(out)
    }

    private fun encodedHandWritten(): List<Byte> {
        out.resetForWrite()
        HandPublish.encodeInto(out, delivery, Retain.NotRetained, TOPIC_NAME, HandPublishProperties.None, payload)
        return bytes(out)
    }

    private fun bytes(b: PlatformBuffer): List<Byte> = List(b.position()) { b[it] }

    @Benchmark
    fun publishDecodeGenerated(bh: Blackhole) {
        val input: ReadBuffer = publish
        val frame = Mqtt5Frames.peek(input, MAX).fold({ it }, { throw IllegalStateException() })
        val head = GenPublish.head(input, frame)
        bh.consume(head.delivery.packetIdOrZero())
        bh.consume(head.topicLength)
        bh.consume(head.payloadLength(input))
    }

    @Benchmark
    fun publishDecodeHandWritten(bh: Blackhole) {
        val input: ReadBuffer = publish
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, MAX).fold({ it }, { throw IllegalStateException() })
        val head = HandPublish.head(input, frame)
        bh.consume(head.delivery.packetIdOrZero())
        bh.consume(head.topicLength)
        bh.consume(head.payloadLength(input))
    }

    @Benchmark
    fun publishEncodeGenerated(bh: Blackhole) {
        out.resetForWrite()
        GenPublish.encodeInto(out, delivery, Retain.NotRetained, TOPIC, GenPublishProperties.None, payload)
        bh.consume(out.position())
    }

    @Benchmark
    fun publishEncodeHandWritten(bh: Blackhole) {
        out.resetForWrite()
        HandPublish.encodeInto(out, delivery, Retain.NotRetained, TOPIC_NAME, HandPublishProperties.None, payload)
        bh.consume(out.position())
    }

    private fun Delivery.packetIdOrZero(): Int = fold({ 0 }, { packetId, _ -> packetId.value })

    private companion object {
        const val TOPIC = "sensors/room-1/temperature"
        val TOPIC_NAME = com.ditchoom.mqtt.core.TopicName.of(TOPIC)
        const val MAX = 1 shl 20
    }
}

/** MQTT 5.0 PUBACK, Success, no properties (4 bytes): decode = peek + decode + both values; encode into a reused buffer. */
@State(Scope.Thread)
open class PubAckBenchmark {
    private lateinit var pubAck: PlatformBuffer
    private lateinit var out: PlatformBuffer
    private val id = PacketId.of(7)

    @Setup
    fun setUp() {
        pubAck = BufferFactory.Default.allocate(16.bytes)
        HandPubAckKind.PubAck.encodeInto(pubAck, id, ReasonCode.Success, HandAckProperties.None)
        pubAck.resetForRead()
        out = BufferFactory.Default.allocate(16.bytes)
        checkUsersBuffer(out)
    }

    @Benchmark
    fun pubAckDecodeGenerated(bh: Blackhole) {
        val input: ReadBuffer = pubAck
        val frame = Mqtt5Frames.peek(input, MAX).fold({ it }, { throw IllegalStateException() })
        val ack = GenPubAckKind.PubAck.decode(input, frame)
        bh.consume(ack.packetId.value)
        bh.consume(ack.reason.raw)
    }

    @Benchmark
    fun pubAckDecodeHandWritten(bh: Blackhole) {
        val input: ReadBuffer = pubAck
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, MAX).fold({ it }, { throw IllegalStateException() })
        val ack = HandPubAckKind.PubAck.decode(input, frame)
        bh.consume(ack.packetId.value)
        bh.consume(ack.reason.raw)
    }

    @Benchmark
    fun pubAckEncodeGenerated(bh: Blackhole) {
        out.resetForWrite()
        GenPubAckKind.PubAck.encodeInto(out, id, ReasonCode.Success, GenAckProperties.None)
        bh.consume(out.position())
    }

    @Benchmark
    fun pubAckEncodeHandWritten(bh: Blackhole) {
        out.resetForWrite()
        HandPubAckKind.PubAck.encodeInto(out, id, ReasonCode.Success, HandAckProperties.None)
        bh.consume(out.position())
    }

    private companion object {
        const val MAX = 1 shl 20
    }
}
