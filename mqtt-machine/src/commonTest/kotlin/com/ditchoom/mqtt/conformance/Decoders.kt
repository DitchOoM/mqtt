package com.ditchoom.mqtt.conformance

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.wire.FixedHeader
import com.ditchoom.mqtt.v5.BinaryProperty
import com.ditchoom.mqtt.v5.TextProperty
import com.ditchoom.mqtt.wire.Mqtt311AckKind
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt311Connect
import com.ditchoom.mqtt.wire.Mqtt311EmptyKind
import com.ditchoom.mqtt.wire.Mqtt311Publish
import com.ditchoom.mqtt.wire.Mqtt311SubAck
import com.ditchoom.mqtt.wire.Mqtt311Subscribe
import com.ditchoom.mqtt.wire.Mqtt311Unsubscribe
import com.ditchoom.mqtt.wire.Mqtt5Auth
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Connect
import com.ditchoom.mqtt.wire.Mqtt5Disconnect
import com.ditchoom.mqtt.wire.Mqtt5PingKind
import com.ditchoom.mqtt.wire.Mqtt5PubAckKind
import com.ditchoom.mqtt.wire.Mqtt5PubRelKind
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.Mqtt5SubAck
import com.ditchoom.mqtt.wire.Mqtt5Subscribe
import com.ditchoom.mqtt.wire.Mqtt5UnsubAck
import com.ditchoom.mqtt.wire.Mqtt5Unsubscribe

/*
 * The generated decoders, one line per whole packet: what the client and a broker would read of it. Every accessor of the
 * lent views is called, so a refusal that waits for an accessor (a property block, a text field) is found here. The
 * packet's bytes are never moved (the position stays) and nothing is kept.
 */

private fun TextProperty.text(): String = if (this is TextProperty.Present) "'$text'" else "-"

private fun BinaryProperty.size(): String = if (this is BinaryProperty.Present) "${bytes.remaining()}B" else "-"

internal object Decoded311 {
    fun summary(
        input: ReadBuffer,
        h: FixedHeader,
    ): String =
        when (h.typeNibble) {
            1 -> {
                val c = Mqtt311Connect.head(input, h)
                "Connect(${c.protocolName(input)} level=${c.level} flags=${c.flags} keepAlive=${c.keepAlive(input).seconds} " +
                    "clientId='${c.clientId(input)}' willTopic=${c.willTopic(input).text()} willPayload=${c.willPayload(input).size()} " +
                    "user=${c.username(input).text()} password=${c.password(input).size()})"
            }
            2 -> Mqtt311ConnAck.decode(input, h).toString()
            3 -> {
                val p = Mqtt311Publish.head(input, h)
                "Publish(${p.delivery} ${p.retain} topic='${p.topic(input)}' payload=${h.totalBytes - p.payloadOffset(input)}B)"
            }
            4, 5, 6, 7, 11 -> {
                val kind = Mqtt311AckKind.entries.first { it.type.nibble == h.typeNibble }
                "${kind.type}(${kind.decode(input, h).packetId})"
            }
            8 -> {
                val s = Mqtt311Subscribe.head(input, h)
                "Subscribe(${s.packetId} ${s.subscriptions(input)})"
            }
            9 -> Mqtt311SubAck.decode(input, h).toString()
            10 -> {
                val u = Mqtt311Unsubscribe.decode(input, h)
                "Unsubscribe(${u.packetId} ${u.filters.map { it.filter }})"
            }
            12, 13, 14 -> {
                val kind = Mqtt311EmptyKind.entries.first { it.type.nibble == h.typeNibble }
                kind.decode(input, h)
                kind.type.toString()
            }
            else -> error("not a 3.1.1 packet: ${h.typeNibble}")
        }
}

internal object Decoded5 {
    fun summary(
        input: ReadBuffer,
        h: FixedHeader,
    ): String =
        when (h.typeNibble) {
            1 -> {
                val c = Mqtt5Connect.head(input, h)
                "Connect(${c.protocolName(input)} level=${c.level} flags=${c.flags} keepAlive=${c.keepAlive(input).seconds} " +
                    "${c.properties(input)} clientId='${c.clientId(input)}' ${c.willProperties(input)} " +
                    "willTopic=${c.willTopic(input).text()} willPayload=${c.willPayload(input).size()} " +
                    "user=${c.username(input).text()} password=${c.password(input).size()})"
            }
            2 -> Mqtt5ConnAck.decode(input, h).toString()
            3 -> {
                val p = Mqtt5Publish.head(input, h)
                "Publish(${p.delivery} ${p.retain} topic='${p.topic(input)}' alias=${p.topicAlias(input)} ${p.properties(input)} " +
                    "payload=${p.payloadLength(input)}B)"
            }
            4, 5 -> {
                val kind = Mqtt5PubAckKind.entries.first { it.type.nibble == h.typeNibble }
                val ack = kind.decode(input, h)
                "${kind.type}(${ack.packetId} ${ack.reason} ${kind.properties(input, h)})"
            }
            6, 7 -> {
                val kind = Mqtt5PubRelKind.entries.first { it.type.nibble == h.typeNibble }
                val ack = kind.decode(input, h)
                "${kind.type}(${ack.packetId} ${ack.reason} ${kind.properties(input, h)})"
            }
            8 -> {
                val s = Mqtt5Subscribe.head(input, h)
                "Subscribe(${s.packetId} ${s.properties(input)} ${s.subscriptions(input)})"
            }
            9 -> Mqtt5SubAck.decode(input, h).toString()
            10 -> {
                val u = Mqtt5Unsubscribe.decode(input, h)
                "Unsubscribe(${u.packetId} ${u.properties} ${u.filters.map { it.filter }})"
            }
            11 -> Mqtt5UnsubAck.decode(input, h).toString()
            12, 13 -> {
                val kind = Mqtt5PingKind.entries.first { it.type.nibble == h.typeNibble }
                kind.decode(input, h)
                kind.type.toString()
            }
            14 -> Mqtt5Disconnect.decode(input, h).toString()
            15 -> Mqtt5Auth.decode(input, h).toString()
            else -> error("not a 5.0 packet: ${h.typeNibble}")
        }
}
