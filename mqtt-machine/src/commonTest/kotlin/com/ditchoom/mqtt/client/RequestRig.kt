package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.PublishProperties
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertEquals

/** A question as the broker reads it. */
internal class Question(
    val packet: String,
    val id: Int,
    val topic: String,
    val responseTopic: String,
    /** The Correlation Data, as hex. */
    val correlation: String,
    val duplicate: Boolean,
)

/** [ClientRig] for a 5.0 client that asks: the test is the broker and the responder. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RequestRig(
    private val scope: TestScope,
    settings: MqttSettings = MqttSettings.Default,
    correlation: Long = ClientRig.CORRELATION,
    connect: (Mqtt5Connect) -> Mqtt5Connect = { it },
) {
    val rig = ClientRig(V5, scope, settings, connect5 = connect, correlation = correlation)
    val mqtt = rig.mqtt as Mqtt5<*>
    val topic = TopicName.of("q/t")

    /** The response's id at the broker: each one it sends is a new message. */
    private var sent = 100

    /** Starts a request whose response is text. Answers a getter of its result, which must be in when it is called. */
    fun ask(
        qos: Confirmed = Confirmed.AtLeastOnce,
        in_: kotlinx.coroutines.CoroutineScope = scope.backgroundScope,
    ): () -> RequestResult<String> {
        val answer = in_.launchAnswer { mqtt.request(topic, ClientRig.payload("question"), qos, ::text) }
        rig.step()
        return answer
    }

    /** The one packet written since the last look, a SUBSCRIBE: granted, or refused with [code]. */
    fun answerSubscribe(code: Int = 1) {
        rig.feed(V5.subAckRaw(rig.listId(subscribe()), code))
    }

    fun subscribe(): String {
        val packet = rig.packets().single()
        assertEquals("82", packet.substring(0, 2), "SUBSCRIBE expected: $packet")
        return packet
    }

    fun question(): Question = questionIn(rig.packets().single())

    fun respond(
        to: Question,
        payload: String = "answer",
        delivery: Delivery = ClientRig.q1(sent++),
    ) = respond(to.correlation, payload, delivery)

    /** A message on the reply topic with [correlation] (hex; empty: none). */
    fun respond(
        correlation: String,
        payload: String = "answer",
        delivery: Delivery = ClientRig.q1(sent++),
        on: String = "clients/rig/replies",
    ) {
        val properties =
            if (correlation.isEmpty()) {
                PublishProperties.None
            } else {
                PublishProperties.None.withCorrelationData(BinaryProperty.Present(fromHex(correlation)))
            }
        rig.feed(publishWith(delivery, on, payload, properties))
    }

    fun ack(
        q: Question,
        type: PacketType = PacketType.PubAck,
        reason: Int = 0,
    ) = rig.feed(V5.ack(type, q.id, reason))

    /** The first request, its reply subscription granted and its question written. */
    fun asked(qos: Confirmed = Confirmed.AtLeastOnce): Pair<() -> RequestResult<String>, Question> {
        val answer = ask(qos)
        answerSubscribe()
        return answer to question()
    }

    /** The link is lost, and the next one is up with the session [present] or not. */
    fun relink(present: SessionPresent) {
        rig.link.lose()
        rig.step()
        rig.clock.advance(60_000_000_000)
        rig.step()
        rig.reconnect(present)
    }

    companion object {
        fun text(payload: ReadBuffer): String = payload.readText(payload.remaining(), Charset.UTF8)

        fun questionIn(packet: String): Question {
            val input = fromHex(packet)
            val frame = Mqtt5Frames.peek(input, Int.MAX_VALUE).fold({ it }, { throw AssertionError("not whole: $packet") })
            assertEquals(3, frame.typeNibble, "PUBLISH expected: $packet")
            val head = Mqtt5Publish.head(input, frame)
            val p = head.properties(input)
            return Question(
                packet,
                head.delivery.fold({ 0 }, { id, _ -> id.value }),
                head.topic(input),
                (p.responseTopic as TextProperty.Present).text,
                (p.correlationData as BinaryProperty.Present).bytes.hex(),
                head.delivery.duplicate,
            )
        }

        fun fromHex(hex: String): ReadBuffer =
            bytes { out -> for (i in hex.indices step 2) out.writeByte(hex.substring(i, i + 2).toInt(16).toByte()) }

        fun publishWith(
            delivery: Delivery,
            topic: String,
            payload: String,
            properties: PublishProperties,
        ): ReadBuffer = bytes { Mqtt5Publish.encodeInto(it, delivery, Retain.NotRetained, topic, properties, payload.toReadBuffer()) }

        fun connAck(
            present: SessionPresent = SessionPresent.Absent,
            properties: ConnAckProperties,
        ): ReadBuffer {
            val out = BufferFactory.managed().allocate(70_000.bytes)
            Mqtt5ConnAck(present, ReasonCode.Success, properties).encodeInto(out)
            out.resetForRead()
            return out
        }

        val QOS0 = QoS.AtMostOnce
    }
}
