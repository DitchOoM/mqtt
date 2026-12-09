@file:Suppress("NoByteArrayInProd")

package bench

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.mqtt.controlpacket.ControlPacket
import com.ditchoom.mqtt.controlpacket.OpaquePublishPayloadCodec
import com.ditchoom.mqtt.controlpacket.QualityOfService
import com.ditchoom.mqtt.controlpacket.TopicName as OldTopicName
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.FixedHeader
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Ack
import com.ditchoom.mqtt.v311.Mqtt311Publish
import com.ditchoom.mqtt.v5.AckProperties
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind
import com.ditchoom.mqtt.v5.Mqtt5Publish
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.TopicAlias
import com.ditchoom.mqtt3.controlpacket.ControlPacketV4Codec
import com.ditchoom.mqtt3.controlpacket.PublishAcknowledgment
import com.ditchoom.mqtt3.controlpacket.PublishMessageV4
import com.ditchoom.mqtt5.controlpacket.ControlPacketV5
import com.ditchoom.mqtt5.controlpacket.ControlPacketV5Codec
import java.lang.management.ManagementFactory

/*
 * Old = the 3.0.0 models (KSP-generated buffer-codec codecs, the production decodeAggregating
 * path with the opaque payload codec, encode through ControlPacket.serialize into the caller's
 * buffer). New = mqtt-v311 / mqtt-v5. Two new decode flavours: "in place" (what the sans-io
 * machine does: head, topic and payload read where they lie) and "owned" (topic String and a
 * payload slice, the closest like-for-like to the old objects).
 */

private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
private const val TOPIC = "sensors/kitchen/temperature"
private val TOPIC_NAME = TopicName.of(TOPIC)

private var sink = 0L

class Case(
    val name: String,
    val bytes: ByteArray,
    val count: Int,
    val runs: List<Pair<String, (ReadBuffer, PlatformBuffer) -> Unit>>,
)

fun main(args: Array<String>) {
    val opts = args.associate { it.substringBefore('=') to it.substringAfter('=') }
    val n = opts["n"]?.toInt() ?: 10_000
    val rounds = opts["rounds"]?.toInt() ?: 21
    val warm = opts["warmup"]?.toInt() ?: 8
    val only = opts["only"]
    println("jvm=${System.getProperty("java.vm.version")} n=$n rounds=$rounds warmup=$warm")
    for (case in cases(n)) {
        if (only != null && !case.name.contains(only)) continue
        val input = BufferFactory.Default.allocate(case.bytes.size)
        input.writeBytes(case.bytes)
        input.resetForRead()
        val out = BufferFactory.Default.allocate(case.bytes.size * 2 + 1024)
        val times = case.runs.associate { it.first to ArrayList<Double>() }
        val bytes = case.runs.associate { it.first to ArrayList<Double>() }
        for (r in 0 until warm + rounds) {
            // interleave: rotate the order every round so no implementation always runs first
            val order = case.runs.indices.map { case.runs[(it + r) % case.runs.size] }
            for ((name, run) in order) {
                input.position(0)
                out.resetForWrite()
                val a0 = threads.currentThreadAllocatedBytes
                val t0 = System.nanoTime()
                run(input, out)
                val t1 = System.nanoTime()
                val a1 = threads.currentThreadAllocatedBytes
                if (r >= warm) {
                    times.getValue(name).add((t1 - t0).toDouble() / case.count)
                    bytes.getValue(name).add((a1 - a0).toDouble() / case.count)
                }
            }
        }
        println("== ${case.name} (${case.bytes.size / case.count} B/msg)")
        for ((name, _) in case.runs) {
            val t = times.getValue(name).sorted()
            val b = bytes.getValue(name).sorted()
            println(
                "  %-28s %8.1f ns [%7.1f – %7.1f]   %7.1f B/msg [%5.1f – %5.1f]".format(
                    name,
                    t[t.size / 2],
                    t.first(),
                    t.last(),
                    b[b.size / 2],
                    b.first(),
                    b.last(),
                ),
            )
        }
    }
    if (sink == 42L) println(sink)
}

/** [all] writes the whole stream of [n] messages. */
private fun concat(
    n: Int,
    all: (PlatformBuffer) -> Unit,
): ByteArray {
    val b = BufferFactory.Default.allocate(n * 1400 + 64)
    all(b)
    b.resetForRead()
    return b.readByteArray(b.remaining())
}

private fun payload(size: Int): PlatformBuffer {
    val p = BufferFactory.Default.allocate(size)
    repeat(size) { p.writeByte((it * 31).toByte()) }
    p.resetForRead()
    return p
}

private inline fun eachFrame(
    input: ReadBuffer,
    version: ProtocolVersion,
    each: (FixedHeader) -> Unit,
) {
    while (input.remaining() > 0) {
        MqttFrames.peek(input, version, Int.MAX_VALUE).fold(
            ready = { frame ->
                each(frame)
                input.position(input.position() + frame.totalBytes)
            },
            needAtLeast = { error("bench stream is whole") },
        )
    }
}

private fun cases(n: Int): List<Case> {
    val ctx = DecodeContext.Empty
    val list = ArrayList<Case>()
    for (size in intArrayOf(16, 1024)) {
        val pay = payload(size)
        val topic = OldTopicName.of(TOPIC)
        val oldV4 = Array(n) { PublishMessageV4.ofRaw(topic, QualityOfService.AT_LEAST_ONCE, pay.also { it.position(0) }, packetIdentifier = 1 + it % 65000) }
        pay.position(0)
        val ids = Array(n) { Delivery.atLeastOnce(PacketId.of(1 + it % 65000)) }
        val bytes = concat(n) { b -> for (d in ids) Mqtt311Publish.encodeInto(b, d, Retain.NotRetained, TOPIC_NAME, pay) }
        list +=
            Case(
                "decode 3.1.1 PUBLISH QoS1 $size B",
                bytes,
                n,
                listOf(
                    "old generated" to { input, _ ->
                        while (input.remaining() > 0) {
                            sink += ControlPacketV4Codec
                                .decodeAggregating(input, ctx, onPublishMessageV4 = { it.complete(OpaquePublishPayloadCodec) })
                                .hashCode()
                        }
                    },
                    "new in place" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V311) { f ->
                            val h = Mqtt311Publish.head(input, f)
                            sink += h.delivery.fold({ 0 }, { id, _ -> id.value }) + h.topicLength +
                                h.withPayload(input) { it.remaining() }
                        }
                    },
                    "new owned (topic+slice)" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V311) { f ->
                            val h = Mqtt311Publish.head(input, f)
                            sink += h.withTopic(input) { it.toString() }.length + h.withPayload(input) { it.readBytes(it.remaining()) }.remaining()
                        }
                    },
                ),
            )
        list +=
            Case(
                "encode 3.1.1 PUBLISH QoS1 $size B",
                bytes,
                n,
                listOf(
                    "old serialize" to { _, out -> for (p in oldV4) (p as ControlPacket).serialize(out) },
                    "new encodeInto" to { _, out -> for (d in ids) Mqtt311Publish.encodeInto(out, d, Retain.NotRetained, TOPIC_NAME, pay) },
                ),
            )
        val oldV5 =
            Array(n) {
                ControlPacketV5.Publish.ofRaw(topic, QualityOfService.AT_LEAST_ONCE, pay.also { it.position(0) }, packetIdentifier = 1 + it % 65000)
            }
        pay.position(0)
        val bytes5 = concat(n) { b -> for (d in ids) Mqtt5Publish.encodeInto(b, d, Retain.NotRetained, TOPIC_NAME, PublishProperties.None, pay) }
        list +=
            Case(
                "decode 5.0 PUBLISH QoS1 $size B",
                bytes5,
                n,
                listOf(
                    "old generated" to { input, _ ->
                        while (input.remaining() > 0) {
                            sink += ControlPacketV5Codec
                                .decodeAggregating(input, ctx, onPublish = { it.complete(OpaquePublishPayloadCodec) })
                                .hashCode()
                        }
                    },
                    "new in place" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V5) { f ->
                            val h = Mqtt5Publish.head(input, f)
                            sink += h.delivery.fold({ 0 }, { id, _ -> id.value }) + h.topicLength +
                                h.withPayload(input) { it.remaining() }
                        }
                    },
                    "new owned (topic+props+slice)" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V5) { f ->
                            val h = Mqtt5Publish.head(input, f)
                            sink += h.withTopic(input, { "" }, { it.toString() }).length + h.properties(input).hashCode() +
                                h.withPayload(input) { it.readBytes(it.remaining()) }.remaining()
                        }
                    },
                ),
            )
        list +=
            Case(
                "encode 5.0 PUBLISH QoS1 $size B",
                bytes5,
                n,
                listOf(
                    "old serialize" to { _, out -> for (p in oldV5) (p as ControlPacket).serialize(out) },
                    "new encodeInto" to { _, out ->
                        for (d in ids) Mqtt5Publish.encodeInto(out, d, Retain.NotRetained, TOPIC_NAME, PublishProperties.None, pay)
                    },
                ),
            )
    }
    // 5.0 PUBLISH carrying a Topic Alias and an empty topic (the steady state of an aliased stream)
    run {
        val pay = payload(16)
        val props = PublishProperties.None.withTopicAlias(TopicAlias.of(7))
        val ids = Array(n) { Delivery.atLeastOnce(PacketId.of(1 + it % 65000)) }
        val old =
            Array(n) {
                ControlPacketV5.Publish.ofRaw(
                    OldTopicName.of(TOPIC),
                    QualityOfService.AT_LEAST_ONCE,
                    pay.also { it.position(0) },
                    packetIdentifier = 1 + it % 65000,
                    properties = com.ditchoom.mqtt5.controlpacket.PublishProperties(topicAlias = 7),
                )
            }
        pay.position(0)
        val bytes = concat(n) { b -> for (d in ids) Mqtt5Publish.encodeInto(b, d, Retain.NotRetained, TOPIC_NAME, props, pay) }
        list +=
            Case(
                "decode 5.0 PUBLISH alias 16 B",
                bytes,
                n,
                listOf(
                    "old generated" to { input, _ ->
                        while (input.remaining() > 0) {
                            sink += ControlPacketV5Codec
                                .decodeAggregating(input, ctx, onPublish = { it.complete(OpaquePublishPayloadCodec) })
                                .hashCode()
                        }
                    },
                    "new in place" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V5) { f ->
                            val h = Mqtt5Publish.head(input, f)
                            sink += h.topicAlias(input).fold({ 0 }, { it }) + h.withPayload(input) { it.remaining() }
                        }
                    },
                ),
            )
        list +=
            Case(
                "encode 5.0 PUBLISH alias 16 B",
                bytes,
                n,
                listOf(
                    "old serialize" to { _, out -> for (p in old) (p as ControlPacket).serialize(out) },
                    "new encodeInto" to { _, out -> for (d in ids) Mqtt5Publish.encodeInto(out, d, Retain.NotRetained, TOPIC_NAME, props, pay) },
                ),
            )
    }
    // PUBACK
    run {
        val idList = Array(n) { PacketId.of(1 + it % 65000) }
        val old4 = Array(n) { PublishAcknowledgment((1 + it % 65000).toUShort()) }
        val bytes = concat(n) { b -> for (id in idList) Mqtt311Ack.PubAck.encodeInto(b, id) }
        list +=
            Case(
                "decode 3.1.1 PUBACK",
                bytes,
                n,
                listOf(
                    "old generated" to { input, _ ->
                        while (input.remaining() > 0) {
                            sink += ControlPacketV4Codec
                                .decodeAggregating(input, ctx, onPublishMessageV4 = { it.complete(OpaquePublishPayloadCodec) })
                                .hashCode()
                        }
                    },
                    "new" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V311) { f -> sink += Mqtt311Ack.PubAck.decode(input, f).value }
                    },
                ),
            )
        list +=
            Case(
                "encode 3.1.1 PUBACK",
                bytes,
                n,
                listOf(
                    "old serialize" to { _, out -> for (p in old4) (p as ControlPacket).serialize(out) },
                    "new encodeInto" to { _, out -> for (id in idList) Mqtt311Ack.PubAck.encodeInto(out, id) },
                ),
            )
        val old5 = Array(n) { ControlPacketV5.PubAck(1 + it % 65000) }
        val bytes5 = concat(n) { b -> for (id in idList) Mqtt5PubAckKind.PubAck.encodeInto(b, id, ReasonCode.Success, AckProperties.None) }
        list +=
            Case(
                "decode 5.0 PUBACK",
                bytes5,
                n,
                listOf(
                    "old generated" to { input, _ ->
                        while (input.remaining() > 0) {
                            sink += ControlPacketV5Codec
                                .decodeAggregating(input, ctx, onPublish = { it.complete(OpaquePublishPayloadCodec) })
                                .hashCode()
                        }
                    },
                    "new" to { input, _ ->
                        eachFrame(input, ProtocolVersion.V5) { f ->
                            val a = Mqtt5PubAckKind.PubAck.decode(input, f)
                            sink += a.packetId.value + a.reason.raw + Mqtt5PubAckKind.PubAck.properties(input, f).hashCode()
                        }
                    },
                ),
            )
        list +=
            Case(
                "encode 5.0 PUBACK",
                bytes5,
                n,
                listOf(
                    "old serialize" to { _, out -> for (p in old5) (p as ControlPacket).serialize(out) },
                    "new encodeInto" to { _, out ->
                        for (id in idList) Mqtt5PubAckKind.PubAck.encodeInto(out, id, ReasonCode.Success, AckProperties.None)
                    },
                ),
            )
    }
    check(PacketType.Publish.nibble == 3)
    return list
}
