@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.v5.PubRelReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.wire.AckProperties
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt311AckKind
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt311EmptyKind
import com.ditchoom.mqtt.wire.Mqtt311Publish
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5PingKind
import com.ditchoom.mqtt.wire.Mqtt5PubRelKind
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.PublishProperties

/** The server's packets of one MQTT version, as a client machine receives them. */
internal class ServerFrames(
    private val version: ProtocolVersion,
) {
    fun connAck(receiveMaximum: Int): ReadBuffer =
        when (version) {
            ProtocolVersion.V311 ->
                built { Mqtt311ConnAck(SessionPresent.Absent, com.ditchoom.mqtt.v311.ConnectReturnCode.Accepted).encodeInto(it) }
            ProtocolVersion.V5 ->
                built {
                    Mqtt5ConnAck(
                        SessionPresent.Absent,
                        ReasonCode.Success,
                        ConnAckProperties.None.withReceiveMaximum(ReceiveMaximum.of(receiveMaximum)),
                    ).encodeInto(it)
                }
        }

    fun publish(
        delivery: Delivery,
        topic: String,
        payload: String,
    ): ReadBuffer =
        when (version) {
            ProtocolVersion.V311 ->
                built { Mqtt311Publish.encodeInto(it, delivery, Retain.NotRetained, topic, payload.toReadBuffer()) }
            ProtocolVersion.V5 ->
                built { Mqtt5Publish.encodeInto(it, delivery, Retain.NotRetained, topic, PublishProperties.None, payload.toReadBuffer()) }
        }

    /** PUBREL, as the sender of a QoS 2 message writes it. */
    fun pubRel(id: Int): ReadBuffer =
        when (version) {
            ProtocolVersion.V311 -> built { Mqtt311AckKind.PubRel.encodeInto(it, PacketId.of(id)) }
            ProtocolVersion.V5 ->
                built { Mqtt5PubRelKind.PubRel.encodeInto(it, PacketId.of(id), PubRelReason.of(0), AckProperties.None) }
        }

    fun pingResp(): ReadBuffer =
        when (version) {
            ProtocolVersion.V311 -> built { Mqtt311EmptyKind.PingResp.encodeInto(it) }
            ProtocolVersion.V5 -> built { Mqtt5PingKind.PingResp.encodeInto(it) }
        }
}

/** A packet written with [write], from position to limit. */
internal fun built(write: (WriteBuffer) -> Unit): ReadBuffer {
    val b = BufferFactory.Default.allocate((1 shl 12).bytes)
    write(b)
    b.resetForRead()
    return b
}
