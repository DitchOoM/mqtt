package com.ditchoom.mqtt.wire

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.v5.bufferOf
import com.ditchoom.mqtt.v5.encoded
import com.ditchoom.mqtt.v5.remainingBytes
import com.ditchoom.mqtt.v5.toHex
import com.ditchoom.mqtt.v5.Mqtt5Disconnect as OracleDisconnect
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind as OracleAckKind
import com.ditchoom.mqtt.v5.Mqtt5Publish as OraclePublish
import com.ditchoom.mqtt.wire.AckProperties as GenAckProperties

/** The packet types the first lent schemas covered (PUBLISH, PUBACK, PUBREC, DISCONNECT). */
val generatedTypes: Set<Int> = setOf(3, 4, 5, 14)

const val LIMIT: Int = 1 shl 20

/**
 * What a decoder made of [bytes], as text both sides must agree on: how many bytes it needs, the
 * typed failure, or every decoded value plus the canonical re-encoding.
 */
fun oracleOutcome(bytes: ByteArray): String {
    val input = bufferOf(bytes)
    try {
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, LIMIT).fold({ it }, { return "need $it" })
        val text =
            when (frame.type.nibble) {
                3 -> {
                    val head = OraclePublish.head(input, frame)
                    val topic = head.withTopic(input, { "" }, { it.toString() })
                    val properties = head.properties(input)
                    val payload = head.withPayload(input) { it.remainingBytes() }
                    val again =
                        encoded(
                            OraclePublish.wireSize(
                                head.delivery,
                                com.ditchoom.mqtt.v5
                                    .topicOf(topic, properties),
                                properties,
                                payload.size,
                            ),
                        ) {
                            OraclePublish.encodeInto(
                                it,
                                head.delivery,
                                head.retain,
                                com.ditchoom.mqtt.v5
                                    .topicOf(topic, properties),
                                properties,
                                bufferOf(payload),
                            )
                        }
                    "publish ${head.delivery} ${head.retain} topic=$topic alias=${head.topicAlias(input)} $properties " +
                        "payload=${payload.toHex()} offset=${head.payloadOffset(input)} -> ${again.toHex()}"
                }
                4, 5 -> {
                    val kind = if (frame.type.nibble == 4) OracleAckKind.PubAck else OracleAckKind.PubRec
                    val ack = kind.decode(input, frame)
                    val properties = kind.properties(input, frame)
                    val again = encoded(kind.wireSize(ack.reason, properties)) { kind.encodeInto(it, ack.packetId, ack.reason, properties) }
                    "ack $kind ${ack.packetId} ${ack.reason} $properties -> ${again.toHex()}"
                }
                14 -> {
                    val d = OracleDisconnect.decode(input, frame)
                    val again = encoded(d.wireSize()) { d.encodeInto(it) }
                    "disconnect ${d.reason} ${d.properties} normal=${d === OracleDisconnect.Normal} -> ${again.toHex()}"
                }
                else -> return "other"
            }
        check(input.position() == 0) { "oracle moved the position" }
        return text
    } catch (e: MqttDecodeException) {
        return "fail ${e.failure}"
    }
}

fun generatedOutcome(bytes: ByteArray): String {
    val input = bufferOf(bytes)
    try {
        val frame = Mqtt5Frames.peek(input, LIMIT).fold({ it }, { return "need $it" })
        val text =
            when (frame.typeNibble) {
                3 -> {
                    val head = Mqtt5Publish.head(input, frame)
                    val topic = head.topic(input)
                    val properties = head.properties(input)
                    val payload = head.withPayload(input) { it.remainingBytes() }
                    val again =
                        encoded(Mqtt5Publish.wireSize(head.delivery, topic, properties, payload.size)) {
                            Mqtt5Publish.encodeInto(it, head.delivery, head.retain, topic, properties, bufferOf(payload))
                        }
                    "publish ${head.delivery} ${head.retain} topic=$topic alias=${head.topicAlias(input)} $properties " +
                        "payload=${payload.toHex()} offset=${head.payloadOffset(input)} -> ${again.toHex()}"
                }
                4, 5 -> {
                    val kind = if (frame.typeNibble == 4) Mqtt5PubAckKind.PubAck else Mqtt5PubAckKind.PubRec
                    val ack = kind.decode(input, frame)
                    val properties: GenAckProperties = kind.properties(input, frame)
                    val again = encoded(kind.wireSize(ack.reason, properties)) { kind.encodeInto(it, ack.packetId, ack.reason, properties) }
                    "ack $kind ${ack.packetId} ${ack.reason} $properties -> ${again.toHex()}"
                }
                14 -> {
                    val d = Mqtt5Disconnect.decode(input, frame)
                    val again = encoded(d.wireSize()) { d.encodeInto(it) }
                    "disconnect ${d.reason} ${d.properties} normal=${d === Mqtt5Disconnect.Normal} -> ${again.toHex()}"
                }
                else -> return "other"
            }
        check(input.position() == 0) { "generated code moved the position" }
        return text
    } catch (e: MqttDecodeException) {
        return "fail ${e.failure}"
    }
}

fun ReadBuffer.firstNibble(): Int = if (remaining() == 0) -1 else (get(position()).toInt() and 0xFF) ushr 4
