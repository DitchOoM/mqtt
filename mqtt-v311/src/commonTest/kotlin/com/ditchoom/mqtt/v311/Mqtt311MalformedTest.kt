package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.EncodeRefusal
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TextProblem
import com.ditchoom.mqtt.core.WireField
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class Mqtt311MalformedTest {
    private fun decode(h: String) {
        reencode(hex(h))
    }

    private val connectHead = "00044d5154540402003c" // MQTT, level 4, clean, keep alive 60

    private fun connect(
        flagsAndRest: String,
        level: String = "04",
    ): String {
        val body = hex("00044d515454$level$flagsAndRest")
        return "10" + body.size.toString(16).padStart(2, '0') + body.toHex()
    }

    @Test
    fun lengthMismatch() {
        // PUBACK must be exactly 2
        val ack = assertDecodeFails<DecodeFailure.LengthMismatch> { decode("4003000102") }
        assertEquals(PacketType.PubAck, ack.type)
        assertEquals(3, ack.declared)
        assertEquals(2, ack.consumed)
        assertDecodeFails<DecodeFailure.LengthMismatch> { decode("400100") }
        val conn = assertDecodeFails<DecodeFailure.LengthMismatch> { decode("20030000ff") }
        assertEquals(PacketType.ConnAck, conn.type)
        val ping = assertDecodeFails<DecodeFailure.LengthMismatch> { decode("c00100") }
        assertEquals(PacketType.PingReq, ping.type)
        assertEquals(1, ping.declared)
        assertEquals(0, ping.consumed)
        // PUBLISH whose topic runs past the remaining length
        val pub = assertDecodeFails<DecodeFailure.LengthMismatch> { decode("3004 0005 6162") }
        assertEquals(PacketType.Publish, pub.type)
        assertEquals(4, pub.declared)
        assertEquals(7, pub.consumed)
        // QoS 1 PUBLISH with no room for its identifier
        assertEquals(7, assertDecodeFails<DecodeFailure.LengthMismatch> { decode("3205 0003612f62") }.consumed)
        // CONNECT with bytes left over after its last field
        val extra = assertDecodeFails<DecodeFailure.LengthMismatch> { decode(connect("02003c 0001 61 ff")) }
        assertEquals(PacketType.Connect, extra.type)
        assertEquals(14, extra.declared)
        assertEquals(13, extra.consumed)
        // CONNECT whose client id runs past the end
        assertEquals(WireField.ClientId, assertDecodeFails<DecodeFailure.LengthMismatch> { decode(connect("02003c 0005 61")) }.field)
        // SUBSCRIBE entry cut inside its options byte
        assertEquals(PacketType.Subscribe, assertDecodeFails<DecodeFailure.LengthMismatch> { decode("8207 000a 0003612f62") }.type)
    }

    @Test
    fun zeroPacketIds() {
        for ((h, type) in listOf(
            "40020000" to PacketType.PubAck,
            "50020000" to PacketType.PubRec,
            "62020000" to PacketType.PubRel,
            "70020000" to PacketType.PubComp,
            "b0020000" to PacketType.UnsubAck,
            "3207 0003612f62 0000" to PacketType.Publish,
            "8206 0000 0001 61 00" to PacketType.Subscribe,
            "9003 0000 00" to PacketType.SubAck,
            "a205 0000 0001 61" to PacketType.Unsubscribe,
        )) {
            assertEquals(type, assertDecodeFails<DecodeFailure.ZeroPacketId> { decode(h) }.type, h)
        }
    }

    @Test
    fun connectRefusals() {
        assertSame(
            DecodeFailure.InvalidProtocolName,
            assertDecodeFails<DecodeFailure.InvalidProtocolName> {
                decode("100c 00044d515458 0402003c 000161")
            },
        )
        assertSame(
            DecodeFailure.InvalidProtocolName,
            assertDecodeFails<DecodeFailure.InvalidProtocolName> {
                decode("100e 00064d5149736470 0302003c 0000")
            },
        )
        assertEquals(5, assertDecodeFails<DecodeFailure.UnsupportedProtocolLevel> { decode(connect("02003c 000161", level = "05")) }.level)
        val reserved = assertDecodeFails<DecodeFailure.ReservedBitSet> { decode(connect("03003c 000161")) }
        assertEquals(WireField.ConnectFlags, reserved.field)
        assertEquals(3, reserved.value)
        assertSame(
            DecodeFailure.WillFlagsWithoutWill,
            assertDecodeFails<DecodeFailure.WillFlagsWithoutWill> { decode(connect("0a003c 000161")) },
        )
        assertSame(
            DecodeFailure.WillFlagsWithoutWill,
            assertDecodeFails<DecodeFailure.WillFlagsWithoutWill> { decode(connect("22003c 000161")) },
        )
        assertSame(
            DecodeFailure.PasswordWithoutUsername,
            assertDecodeFails<DecodeFailure.PasswordWithoutUsername> {
                decode(connect("42003c 000161 000170"))
            },
        )
        assertEquals(WireField.WillQoS, assertDecodeFails<DecodeFailure.InvalidQoS> { decode(connect("1e003c 000161 000177 0000")) }.field)
        val emptyWill = assertDecodeFails<DecodeFailure.InvalidText> { decode(connect("06003c 000161 0000 0000")) }
        assertEquals(WireField.WillTopic, emptyWill.field)
        assertEquals(TextProblem.Empty, emptyWill.problem)
        val wild = assertDecodeFails<DecodeFailure.InvalidText> { decode(connect("06003c 000161 000123 0000")) }
        assertEquals(TextProblem.WildcardInTopicName, wild.problem)
        assertEquals(TextProblem.IllFormed, assertDecodeFails<DecodeFailure.InvalidText> { decode(connect("02003c 0001c0")) }.problem)
    }

    @Test
    fun connAckRefusals() {
        val flags = assertDecodeFails<DecodeFailure.ReservedBitSet> { decode("20020200") }
        assertEquals(WireField.ConnAckFlags, flags.field)
        assertEquals(2, flags.value)
        assertSame(DecodeFailure.SessionPresentOnRefusal, assertDecodeFails<DecodeFailure.SessionPresentOnRefusal> { decode("20020105") })
    }

    @Test
    fun subscriptionRefusals() {
        val opts = assertDecodeFails<DecodeFailure.ReservedBitSet> { decode("8206 000a 0001 61 04") }
        assertEquals(WireField.SubscriptionOptions, opts.field)
        assertEquals(4, opts.value)
        assertEquals(WireField.SubscriptionOptions, assertDecodeFails<DecodeFailure.InvalidQoS> { decode("8206 000a 0001 61 03") }.field)
        assertEquals(PacketType.Subscribe, assertDecodeFails<DecodeFailure.EmptyList> { decode("8202 000a") }.type)
        assertEquals(PacketType.Unsubscribe, assertDecodeFails<DecodeFailure.EmptyList> { decode("a202 000a") }.type)
        assertEquals(PacketType.SubAck, assertDecodeFails<DecodeFailure.EmptyList> { decode("9002 000a") }.type)
        assertEquals(
            TextProblem.MisplacedWildcard,
            assertDecodeFails<DecodeFailure.InvalidText> {
                decode("8206 000a 0001 23 00".replace("0001 23", "0002 6123").replace("8206", "8207"))
            }.problem,
        )
        assertEquals(TextProblem.Empty, assertDecodeFails<DecodeFailure.InvalidText> { decode("8205 000a 0000 00") }.problem)
    }

    @Test
    fun publishTopicRefusals() {
        val empty = assertDecodeFails<DecodeFailure.InvalidText> { decode("3002 0000") }
        assertEquals(WireField.TopicName, empty.field)
        assertEquals(TextProblem.Empty, empty.problem)
        assertEquals(TextProblem.WildcardInTopicName, assertDecodeFails<DecodeFailure.InvalidText> { decode("3003 0001 2b") }.problem)
        assertEquals(TextProblem.NullCharacter, assertDecodeFails<DecodeFailure.InvalidText> { decode("3003 0001 00") }.problem)
    }

    @Test
    fun encodeRefusalsWriteNothing() {
        val out = writable(64)
        assertEquals(
            PacketType.Subscribe,
            assertEncodeRefused<EncodeRefusal.EmptyList> {
                Mqtt311Subscribe(PacketId.of(1), emptyList()).encodeInto(out)
            }.type,
        )
        assertEquals(
            PacketType.Unsubscribe,
            assertEncodeRefused<EncodeRefusal.EmptyList> {
                Mqtt311Unsubscribe(PacketId.of(1), emptyList()).encodeInto(out)
            }.type,
        )
        assertEquals(
            PacketType.SubAck,
            assertEncodeRefused<EncodeRefusal.EmptyList> {
                Mqtt311SubAck(PacketId.of(1), emptyList()).encodeInto(out)
            }.type,
        )
        val topic =
            assertEncodeRefused<EncodeRefusal.InvalidText> {
                Mqtt311Publish.encodeInto(out, Delivery.AtMostOnce, Retain.NotRetained, "a/#", bufferOf(ByteArray(0)))
            }
        assertEquals(TextProblem.WildcardInTopicName, topic.problem)
        assertEquals(
            TextProblem.Empty,
            assertEncodeRefused<EncodeRefusal.InvalidText> {
                Mqtt311Publish.encodeInto(out, Delivery.AtMostOnce, Retain.NotRetained, "", bufferOf(ByteArray(0)))
            }.problem,
        )
        assertEquals(
            TextProblem.MisplacedWildcard,
            assertEncodeRefused<EncodeRefusal.InvalidText> {
                Mqtt311Subscribe(PacketId.of(1), listOf(Mqtt311Subscription("a#", QoS.AtMostOnce))).encodeInto(out)
            }.problem,
        )
        assertEquals(
            WireField.WillTopic,
            assertEncodeRefused<EncodeRefusal.InvalidText> {
                Mqtt311Connect(
                    "c",
                ).withWill(Mqtt311Will.Message("", bufferOf(ByteArray(0)), QoS.AtMostOnce, Retain.NotRetained)).encodeInto(out)
            }.field,
        )
        assertEquals(0, out.position())

        val small = writable(8)
        small.writeByte(1)
        val room =
            assertEncodeRefused<EncodeRefusal.NoRoom> {
                Mqtt311Publish.encodeInto(small, Delivery.AtMostOnce, Retain.NotRetained, "a/b", bufferOf(ByteArray(4)))
            }
        assertEquals(11, room.needed)
        assertEquals(7, room.remaining)
        assertEquals(1, small.position())
        val tiny = writable(3)
        assertEncodeRefused<EncodeRefusal.NoRoom> { Mqtt311Ack.PubAck.encodeInto(tiny, PacketId.of(1)) }
        assertEncodeRefused<EncodeRefusal.NoRoom> { Mqtt311ConnAck.accepted(com.ditchoom.mqtt.core.SessionPresent.Absent).encodeInto(tiny) }
        assertEncodeRefused<EncodeRefusal.NoRoom> { Mqtt311Connect("c").encodeInto(tiny) }
        assertEquals(0, tiny.position())
        val one = writable(1)
        assertEncodeRefused<EncodeRefusal.NoRoom> { Mqtt311Empty.PingReq.encodeInto(one) }
        assertEquals(0, one.position())
    }
}
