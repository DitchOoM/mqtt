package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.SessionStart
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Mqtt311RoundTripTest {
    private val fixtures = V311Fixtures.all()

    @Test
    fun everyPacketRoundTrips() {
        assertTrue(fixtures.size > 60)
        for ((name, bytes) in fixtures) assertBytes(bytes, reencode(bytes), name)
    }

    @Test
    fun everySplitOffset() {
        for ((name, bytes) in fixtures) {
            val whole = bytes.size
            for (k in 0 until whole) {
                val need = peek(bufferOf(bytes.copyOf(k))).need()
                assertTrue(need in (k + 1)..whole, "$name split $k needs $need")
            }
            assertBytes(bytes, reencode(bytes), name)
        }
    }

    @Test
    fun publishHeadIsReadableBeforeThePayloadArrives() {
        for ((name, bytes) in fixtures.filter { it.second[0].toInt() and 0xF0 == 0x30 }) {
            val whole = peek(bufferOf(bytes)).ready()
            val reference = Mqtt311Publish.head(bufferOf(bytes), whole)
            var k = 0
            var steps = 0
            while (true) {
                val prefix = bufferOf(bytes.copyOf(k))
                val header =
                    com.ditchoom.mqtt.core.MqttFrames.peekHeader(
                        prefix,
                        com.ditchoom.mqtt.core.ProtocolVersion.V311,
                        Int.MAX_VALUE,
                    )
                val next =
                    header.fold(
                        ready = { frame ->
                            val need = Mqtt311Publish.headBytes(prefix, frame)
                            if (need <= k) {
                                val head = Mqtt311Publish.head(prefix, frame)
                                assertEquals(reference, head, name)
                                assertEquals(k, head.payloadOffset, "$name: head complete exactly at its own size")
                                -1
                            } else {
                                need
                            }
                        },
                        needAtLeast = { it },
                    )
                if (next < 0) break
                assertTrue(next > k, "$name: $k -> $next")
                k = next
                steps++
            }
            assertTrue(steps in 2..5, "$name took $steps steps")
        }
    }

    @Test
    fun twoPacketsBackToBackAndGarbageBehind() {
        val a = fixtures.first { it.first == "publish d1 Retained" }.second
        val b = fixtures.first { it.first == "ack PubAck" }.second
        val input = bufferOf(a + b + hex("ff"))
        assertBytes(a, reencodeNext(input))
        assertBytes(b, reencodeNext(input))
        assertEquals(1, input.remaining())
        // a lone 0xFF is a reserved type on 3.1.1 but needs a second byte first
        assertEquals(2, peek(input).need())
    }

    @Test
    fun decodedFields() {
        val pub = bufferOf(fixtures.first { it.first == "publish d2 Retained" }.second)
        val frame = peek(pub).ready()
        val head = Mqtt311Publish.head(pub, frame)
        assertEquals(QoS.AtLeastOnce, head.delivery.qos)
        assertEquals(true, head.delivery.duplicate)
        assertEquals(65535, head.delivery.fold({ 0 }, { id, _ -> id.value }))
        assertEquals(Retain.Retained, head.retain)
        assertEquals("a/b", head.withTopic(pub) { it.toString() })
        assertEquals(3, head.topicLength)
        assertEquals(16, head.payloadLength)
        assertEquals(3, head.withTopic(pub) { it.utf8Length })
        assertEquals(0, pub.position())

        val ack = bufferOf(hex("40021234"))
        assertEquals(PacketId.of(0x1234), Mqtt311Ack.PubAck.decode(ack, peek(ack).ready()))

        val connack = bufferOf(hex("20020100"))
        val c = Mqtt311ConnAck.decode(connack, peek(connack).ready())
        assertEquals(SessionPresent.Present, c.sessionPresent)
        assertSame(ConnectReturnCode.Accepted, c.returnCode)
        val refused = bufferOf(hex("20020009"))
        val r = Mqtt311ConnAck.decode(refused, peek(refused).ready())
        assertEquals(SessionPresent.Absent, r.sessionPresent)
        assertEquals(9, assertIs<ConnectReturnCode.Unrecognized>(r.returnCode).raw)
        assertSame(ConnectReturnCode.of(9), r.returnCode)

        val suback = bufferOf(fixtures.first { it.first == "suback many" }.second)
        val s = Mqtt311SubAck.decode(suback, peek(suback).ready())
        assertEquals(listOf(0, 2, 0x80, 0x42), s.returnCodes.map { it.raw })
        assertSame(SubAckReturnCode.GrantedQoS2, s.returnCodes[1])
        assertEquals(QoS.ExactlyOnce, (s.returnCodes[1] as SubAckReturnCode.Granted).qos)
        assertIs<SubAckReturnCode.Unrecognized>(s.returnCodes[3])
    }

    @Test
    fun specConnectVariableHeader() {
        val c =
            Mqtt311Connect("x")
                .withKeepAlive(KeepAlive.seconds(10))
                .withWill(Mqtt311Will.Message(TopicName.of("w"), bufferOf(ByteArray(0)), QoS.AtLeastOnce, Retain.NotRetained))
                .withCredentials(Mqtt311Credentials.UsernameAndPassword("u", bufferOf(hex("70"))))
        val bytes = encoded(c.wireSize()) { c.encodeInto(it) }
        assertEquals(0x10, bytes[0].toInt())
        assertBytes(hex("00044d51545404ce000a"), bytes.copyOfRange(2, 12))
        assertBytes(hex("0001780001770000000175000170"), bytes.copyOfRange(12, bytes.size))
        val input = bufferOf(bytes)
        val d = Mqtt311Connect.decode(input, peek(input).ready())
        assertEquals("x", d.clientId)
        assertEquals(10, d.keepAlive.seconds)
        assertEquals(SessionStart.Clean, d.sessionStart)
        val w = assertIs<Mqtt311Will.Message>(d.will)
        assertEquals(TopicName.of("w"), w.topic)
        assertEquals(QoS.AtLeastOnce, w.qos)
        assertEquals(Retain.NotRetained, w.retain)
        assertEquals(0, w.payload.remaining())
        val cred = assertIs<Mqtt311Credentials.UsernameAndPassword>(d.credentials)
        assertEquals("u", cred.username)
        assertEquals(0x70, cred.password.readByte().toInt())
    }

    @Test
    fun specPublishVariableHeader() {
        val bytes =
            encoded(
                9,
            ) {
                Mqtt311Publish.encodeInto(
                    it,
                    Delivery.atLeastOnce(PacketId.of(10)),
                    Retain.NotRetained,
                    TopicName.of("a/b"),
                    bufferOf(ByteArray(0)),
                )
            }
        assertBytes(hex("3207 0003612f62000a"), bytes)
        val input = bufferOf(bytes)
        val head = Mqtt311Publish.head(input, peek(input).ready())
        assertEquals("a/b", head.withTopic(input) { it.toString() })
        assertEquals(Delivery.atLeastOnce(PacketId.of(10)), head.delivery)
        assertEquals(0, head.payloadLength)
        assertEquals(9, head.payloadOffset)
    }

    @Test
    fun specHeadOnlyEncodeLeavesRoomForALinkedPayload() {
        val head =
            encoded(
                9,
            ) { Mqtt311Publish.encodeHeadInto(it, Delivery.atLeastOnce(PacketId.of(10)), Retain.NotRetained, TopicName.of("a/b"), 100) }
        assertBytes(hex("326b 0003612f62000a"), head)
    }

    @Test
    fun specSubscribeSubAckUnsubscribe() {
        val sub =
            Mqtt311Subscribe(
                PacketId.of(10),
                listOf(
                    Mqtt311Subscription(TopicFilter.of("a/b"), QoS.AtLeastOnce),
                    Mqtt311Subscription(TopicFilter.of("c/d"), QoS.ExactlyOnce),
                ),
            )
        assertBytes(hex("820e 000a 0003612f6201 0003632f6402"), encoded(sub.wireSize()) { sub.encodeInto(it) })
        val subIn = bufferOf(hex("820e 000a 0003612f6201 0003632f6402"))
        val d = Mqtt311Subscribe.decode(subIn, peek(subIn).ready())
        assertEquals(10, d.packetId.value)
        assertEquals(listOf("a/b" to QoS.AtLeastOnce, "c/d" to QoS.ExactlyOnce), d.subscriptions.map { it.filter.toString() to it.qos })

        val suback =
            Mqtt311SubAck(PacketId.of(10), listOf(SubAckReturnCode.GrantedQoS0, SubAckReturnCode.GrantedQoS2, SubAckReturnCode.Failure))
        assertBytes(hex("9005 000a 000280"), encoded(suback.wireSize()) { suback.encodeInto(it) })

        val unsub = Mqtt311Unsubscribe(PacketId.of(10), listOf(TopicFilter.of("a/b"), TopicFilter.of("c/d")))
        assertBytes(hex("a20c 000a 0003612f62 0003632f64"), encoded(unsub.wireSize()) { unsub.encodeInto(it) })
        val unIn = bufferOf(hex("a20c 000a 0003612f62 0003632f64"))
        assertEquals(listOf("a/b", "c/d"), Mqtt311Unsubscribe.decode(unIn, peek(unIn).ready()).filters.map { it.toString() })
    }

    @Test
    fun fixedSizes() {
        assertBytes(hex("c000"), encoded(2) { Mqtt311Empty.PingReq.encodeInto(it) })
        assertBytes(hex("d000"), encoded(2) { Mqtt311Empty.PingResp.encodeInto(it) })
        assertBytes(hex("e000"), encoded(2) { Mqtt311Empty.Disconnect.encodeInto(it) })
        assertBytes(hex("62020001"), encoded(4) { Mqtt311Ack.PubRel.encodeInto(it, PacketId.of(1)) })
        assertBytes(hex("b0020001"), encoded(4) { Mqtt311Ack.UnsubAck.encodeInto(it, PacketId.of(1)) })
        assertEquals(PacketType.UnsubAck, Mqtt311Ack.UnsubAck.type)
    }
}
