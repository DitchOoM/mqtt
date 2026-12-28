package com.ditchoom.mqtt.v5

import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Mqtt5SpecBytesTest {
    @Test
    fun connectVariableHeaderMatchesSpecExample() {
        // §3.1.2.11 example: level 5, flags C2 (user name, password, clean start), keep alive 10, Session Expiry 10.
        val wire = hex("10 19 00 04 4d 51 54 54 05 c2 00 0a 05 11 00 00 00 0a 00 01 63 00 01 75 00 01 70")
        val connect =
            Mqtt5Connect("c")
                .withKeepAlive(KeepAlive.seconds(10))
                .withSessionPolicy(SessionPolicy.AlwaysClean)
                .withCredentials(Mqtt5Credentials.UsernameAndPassword("u", bytesOf("p")))
                .withProperties(ConnectProperties.Default.withSessionExpiry(Interval.seconds(10)))
        assertContentEquals(wire, encodeAny(connect))
        val d = assertIs<Mqtt5Connect>(decodeAny(wire))
        assertEquals("c", d.clientId)
        assertEquals(KeepAlive.seconds(10), d.keepAlive)
        assertEquals(SessionPolicy.AlwaysClean, d.sessionPolicy)
        assertSame(Mqtt5Will.None, d.will)
        val cred = assertIs<Mqtt5Credentials.UsernameAndPassword>(d.credentials)
        assertEquals("u", cred.username)
        assertContentEquals(hex("70"), cred.password.remainingBytes())
        assertEquals(Interval.seconds(10), d.properties.sessionExpiry)
        assertEquals(ReceiveMaximum.Default, d.properties.receiveMaximum)
    }

    @Test
    fun pubAckShortForms() {
        val two = assertIs<AckView>(decodeAny(hex("40 02 00 01")))
        assertEquals(1, two.ack.packetId.value)
        assertSame(ReasonCode.Success, two.ack.reason)
        assertSame(AckProperties.None, two.properties)
        assertContentEquals(hex("40 02 00 01"), encodeAny(two))
        val three = assertIs<AckView>(decodeAny(hex("40 03 00 01 10")))
        assertSame(ReasonCode.NoMatchingSubscribers, three.ack.reason)
        assertContentEquals(hex("40 03 00 01 10"), encodeAny(three))
    }

    @Test
    fun disconnectAndConnAckShortForms() {
        assertSame(Mqtt5Disconnect.Normal, decodeAny(hex("e0 00")))
        assertContentEquals(hex("e0 00"), encodeAny(Mqtt5Disconnect.Normal))
        assertContentEquals(hex("e0 00"), encodeAny(Mqtt5Disconnect(ReasonCode.NormalDisconnection)))
        val ack = assertIs<Mqtt5ConnAck>(decodeAny(hex("20 03 00 00 00")))
        assertEquals(SessionPresent.Absent, ack.sessionPresent)
        assertSame(ReasonCode.Success, ack.reason)
        assertSame(ConnAckProperties.Default, ack.properties)
        assertContentEquals(hex("20 03 00 00 00"), encodeAny(Mqtt5ConnAck.accepted(SessionPresent.Absent, ConnAckProperties.Default)))
        assertContentEquals(hex("20 03 01 00 00"), encodeAny(Mqtt5ConnAck.accepted(SessionPresent.Present, ConnAckProperties.Default)))
        assertContentEquals(hex("20 03 00 87 00"), encodeAny(Mqtt5ConnAck.refused(ReasonCode.NotAuthorized, ConnAckProperties.Default)))
    }

    @Test
    fun knownShortPackets() {
        assertContentEquals(hex("c0 00"), encodeAny(Mqtt5Empty.PingReq))
        assertContentEquals(hex("d0 00"), encodeAny(Mqtt5Empty.PingResp))
        assertContentEquals(hex("f0 00"), encodeAny(Mqtt5Auth(ReasonCode.Success, AuthProperties.None)))
        assertContentEquals(hex("f0 02 18 00"), encodeAny(Mqtt5Auth(ReasonCode.ContinueAuthentication, AuthProperties.None)))
        assertContentEquals(hex("e0 01 04"), encodeAny(Mqtt5Disconnect(ReasonCode.DisconnectWithWillMessage)))
        val rel = Mqtt5PubRelKind.PubRel
        assertContentEquals(
            hex("62 02 00 05"),
            encoded(rel.wireSize(ReasonCode.Success, AckProperties.None)) {
                rel.encodeInto(it, PacketId.of(5), ReasonCode.Success, AckProperties.None)
            },
        )
        // SUBSCRIBE id 10, no properties, "a" at QoS 1 with No Local.
        val sub =
            Mqtt5Subscribe(
                PacketId.of(10),
                listOf(
                    Mqtt5Subscription(
                        TopicFilter.of("a"),
                        SubscriptionOptions.of(QoS.AtLeastOnce).withLocalDelivery(LocalDelivery.NoLocal),
                    ),
                ),
            )
        assertContentEquals(hex("82 07 00 0a 00 00 01 61 05"), encodeAny(sub))
        assertContentEquals(hex("90 04 00 0a 00 01"), encodeAny(Mqtt5SubAck(PacketId.of(10), listOf(ReasonCode.GrantedQoS1))))
        assertContentEquals(hex("a2 06 00 0a 00 00 01 61"), encodeAny(Mqtt5Unsubscribe(PacketId.of(10), listOf(TopicFilter.of("a")))))
        assertContentEquals(hex("b0 04 00 0a 00 11"), encodeAny(Mqtt5UnsubAck(PacketId.of(10), listOf(ReasonCode.NoSubscriptionExisted))))
        // PUBLISH QoS 0 "a/b" "hi": empty property block.
        assertContentEquals(
            hex("30 08 00 03 61 2f 62 00 68 69"),
            publishBytes(
                com.ditchoom.mqtt.Delivery.AtMostOnce,
                com.ditchoom.mqtt.Retain.NotRetained,
                "a/b",
                PublishProperties.None,
                "hi".encodeToByteArray(),
            ),
        )
    }

    @Test
    fun codesIllegalForAPacketAreTheInternedUnrecognized() {
        val a = PubAckReason.of(0x81)
        val u = assertIs<ReasonCode.Unrecognized>(a)
        assertEquals(0x81, u.raw)
        assertSame(a, PubAckReason.of(0x81))
        assertNotEquals<ReasonCode>(ReasonCode.MalformedPacket, a)
        assertSame(ReasonCode.MalformedPacket, DisconnectReason.of(0x81))
        // The same interned instance answers in every view that does not name the byte.
        assertSame<Any>(PubRelReason.of(0x81), AuthReason.of(0x81))
        assertSame<Any>(PubAckReason.of(0x81), UnsubAckReason.of(0x81))
        assertIs<ReasonCode.Unrecognized>(DisconnectReason.of(0x02))
        assertIs<ReasonCode.Unrecognized>(SubAckReason.of(0x03))
        assertIs<ReasonCode.Unrecognized>(PubRelReason.of(0x10))
        assertIs<ReasonCode.Unrecognized>(AuthReason.of(0x01))
        assertSame(ReasonCode.GrantedQoS2, SubAckReason.of(0x02))
        assertSame(ReasonCode.NormalDisconnection, DisconnectReason.of(0x00))
        assertSame(ReasonCode.Success, PubAckReason.of(0x00))
        assertSame(ReasonCode.ContinueAuthentication, AuthReason.of(0x18))
    }

    @Test
    fun everyNamedCodeRoundTripsThroughEachViewThatAllowsIt() {
        val views: List<(Int) -> ReasonCode> =
            listOf(
                ConnAckReason::of,
                PubAckReason::of,
                PubRelReason::of,
                SubAckReason::of,
                UnsubAckReason::of,
                DisconnectReason::of,
                AuthReason::of,
            )
        for (view in views) {
            for (raw in 0..255) {
                val code = view(raw)
                assertEquals(raw, code.raw)
                assertSame(code, view(raw))
                assertEquals(raw >= 0x80, code.isFailure)
            }
        }
    }

    @Test
    fun connAckRefusalCoversEveryNonSuccessCode() {
        for (raw in 0..255) {
            val code = ConnAckReason.of(raw)
            if (raw == 0) {
                assertSame(ReasonCode.Success, code)
            } else {
                assertIs<ConnAckReason.Refusal>(code)
            }
        }
        val named = (0x80..0xA2).map { ConnAckReason.of(it) }.filter { it !is ReasonCode.Unrecognized }
        assertEquals(21, named.size, "named CONNACK refusals: $named")
        // A refused CONNACK with an unrecognized byte still decodes, as a refusal.
        val odd = assertIs<Mqtt5ConnAck>(decodeAny(hex("20 03 00 05 00")))
        assertIs<ConnAckReason.Refusal>(odd.reason)
        assertTrue(odd.reason is ReasonCode.Unrecognized)
    }

    @Test
    fun subAckGrantedMapsQoS() {
        for (q in QoS.entries) {
            val g = SubAckReason.granted(q)
            assertEquals(q, g.qos)
            assertEquals(q.level, g.raw)
            assertSame(g, SubAckReason.of(q.level))
        }
    }
}
