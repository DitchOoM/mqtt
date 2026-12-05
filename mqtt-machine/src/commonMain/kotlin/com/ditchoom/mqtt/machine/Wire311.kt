@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.v311.ConnectReturnCode
import com.ditchoom.mqtt.v311.Mqtt311Ack
import com.ditchoom.mqtt.v311.Mqtt311ConnAck
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Empty
import com.ditchoom.mqtt.v311.Mqtt311Publish
import com.ditchoom.mqtt.v311.Mqtt311SubAck
import com.ditchoom.mqtt.v311.Mqtt311Subscribe
import com.ditchoom.mqtt.v311.Mqtt311Subscription
import com.ditchoom.mqtt.v311.Mqtt311Unsubscribe
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.ResetCode

/**
 * MQTT 3.1.1 over the hand-written codecs. 3.1.1 carries no codes on DISCONNECT, so its end code is [Unit]. Messages
 * past [inboundWindow] wait in the store (§5.1, decision 32).
 */
internal class Wire311(
    private val connect: Mqtt311Connect,
    override val inboundWindow: Int,
) : HandWrittenWire<Unit>(ProtocolVersion.V311) {
    private val connectBytes = connect.wireSize()

    override val keepAliveSeconds: Int get() = connect.keepAlive.seconds
    override val pastWindow: PastWindow get() = PastWindow.Held

    override fun connectSize(): Int = connectBytes

    override fun writeConnect(out: WriteBuffer) = connect.encodeInto(out)

    override fun connAck(input: ReadBuffer): ConnAckView {
        val ack = Mqtt311ConnAck.decode(input, header)
        return ConnAckView.of(ack.returnCode.raw, ack.sessionPresent == SessionPresent.Present, MAX_IDS, -1)
    }

    override fun refusal(reason: Int): EndDetail = ConnectRefused(ConnectReturnCode.of(reason))

    override fun publishDelivery(input: ReadBuffer): Delivery = Mqtt311Publish.head(input, header).delivery

    override fun ack(input: ReadBuffer): AckView = AckView(ackKind(header.type).decode(input, header).value)

    override fun listAck(input: ReadBuffer): ListAckView =
        if (header.type == PacketType.UnsubAck) {
            ListAckView(Mqtt311Ack.UnsubAck.decode(input, header).value, NoCodes)
        } else {
            val ack = Mqtt311SubAck.decode(input, header)
            ListAckView(ack.packetId.value, IntArray(ack.returnCodes.size) { ack.returnCodes[it].raw })
        }

    override fun checkEmpty() = Mqtt311Empty.PingResp.check(header)

    override fun disconnect(input: ReadBuffer) = Mqtt311Empty.Disconnect.check(header)

    override fun ackSize(reason: Int): Int = Mqtt311Ack.WIRE_SIZE

    override fun writeAck(
        out: WriteBuffer,
        type: PacketType,
        id: Int,
        reason: Int,
    ) = ackKind(type).encodeInto(out, PacketId.unchecked(id))

    override fun writePingRequest(out: WriteBuffer) = Mqtt311Empty.PingReq.encodeInto(out)

    override fun disconnectSize(reason: Unit): Int = Mqtt311Empty.WIRE_SIZE

    override fun writeDisconnect(
        out: WriteBuffer,
        reason: Unit,
    ) = Mqtt311Empty.Disconnect.encodeInto(out)

    override val normal: Unit get() = Unit

    override fun violation(failure: DecodeFailure) = Unit

    override val protocolError: Unit get() = Unit

    override val windowExceeded: Unit get() = Unit

    override fun reset(code: ResetCode) = Unit

    private fun ackKind(type: PacketType): Mqtt311Ack =
        when (type) {
            PacketType.PubAck -> Mqtt311Ack.PubAck
            PacketType.PubRec -> Mqtt311Ack.PubRec
            PacketType.PubRel -> Mqtt311Ack.PubRel
            else -> Mqtt311Ack.PubComp
        }

    private companion object {
        const val MAX_IDS = 0xFFFF
        val NoCodes = IntArray(0)
    }
}

/** A 3.1.1 PUBLISH to send. Sized (and so checked) when built. */
internal class Publish311(
    private val topic: String,
    private val payload: ReadBuffer,
    private val retain: Retain,
    delivery: Delivery,
) : PublishBody {
    override val size: Int = Mqtt311Publish.wireSize(delivery, topic, payload.remaining())

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) = Mqtt311Publish.encodeInto(out, delivery, retain, topic, payload)
}

/** A 3.1.1 SUBSCRIBE to send. */
internal class Subscribe311(
    private val subscriptions: List<Mqtt311Subscription>,
) : ListBody {
    override val type: PacketType get() = PacketType.Subscribe
    override val size: Int = Mqtt311Subscribe(PacketId.of(1), subscriptions).wireSize()

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt311Subscribe(PacketId.unchecked(id), subscriptions).encodeInto(out)
}

/** A 3.1.1 UNSUBSCRIBE to send. */
internal class Unsubscribe311(
    private val filters: List<String>,
) : ListBody {
    override val type: PacketType get() = PacketType.Unsubscribe
    override val size: Int = Mqtt311Unsubscribe(PacketId.of(1), filters).wireSize()

    override fun write(
        out: WriteBuffer,
        id: Int,
    ) = Mqtt311Unsubscribe(PacketId.unchecked(id), filters).encodeInto(out)
}
