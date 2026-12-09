package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.InvalidTopicAlias
import com.ditchoom.mqtt.MalformedPacket
import com.ditchoom.mqtt.UnknownTopicAlias
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v5.Mqtt5Publish
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.PublishTopic
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.TopicAlias
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** MQTT 5.0 §3.3.2.3.4: the server's Topic Aliases, per link, up to the maximum our CONNECT announced. */
class AliasTests {
    private fun named(
        topic: String,
        alias: Int,
        payload: String = "p",
    ): ReadBuffer =
        bytes {
            Mqtt5Publish.encodeInto(
                it,
                Delivery.AtMostOnce,
                Retain.NotRetained,
                TopicName.of(topic),
                PublishProperties.None.withTopicAlias(TopicAlias.of(alias)),
                payload.toReadBuffer(),
            )
        }

    private fun aliasOnly(
        alias: Int,
        payload: String = "p",
    ): ReadBuffer =
        bytes {
            Mqtt5Publish.encodeInto(
                it,
                Delivery.AtMostOnce,
                Retain.NotRetained,
                PublishTopic.Aliased(TopicAlias.of(alias)),
                PublishProperties.None,
                payload.toReadBuffer(),
            )
        }

    private fun Rig<*>.resolved(i: Int): String = assertIs<InboundTopic.Resolved>(inbound.topics[i]).name.toString()

    private fun live(maximum: Int): Rig<com.ditchoom.mqtt.v5.DisconnectReason> = Rig(V5, topicAliasMaximum = maximum).also { it.live() }

    @Test
    fun aNameWithAnAliasSetsItAndAnAliasOnlyPublishReadsIt() {
        val r = live(10)
        r.link.feed(named("sensors/a", 3))
        r.link.feed(aliasOnly(3))
        assertEquals(listOf("sensors/a", "sensors/a"), listOf(r.resolved(0), r.resolved(1)))
        assertTrue(!r.link.isEnded)
    }

    @Test
    fun aPlainNameWithoutAnAliasIsInFrame() {
        val r = live(10)
        r.link.feed(V5.publish(Delivery.AtMostOnce, "t/a", "p"))
        assertSame(InboundTopic.InFrame, r.inbound.topics[0])
    }

    @Test
    fun theNameAgainKeepsTheMappingWithoutANewOne() {
        val r = live(10)
        r.link.feed(named("sensors/a", 3))
        r.link.feed(named("sensors/a", 3))
        r.link.feed(aliasOnly(3))
        assertSame(r.inbound.topics[0], r.inbound.topics[1])
        assertSame(r.inbound.topics[0], r.inbound.topics[2])
    }

    @Test
    fun aNewNameRemapsTheAliasAndAnEarlierMessageKeepsItsName() {
        val r = live(10)
        r.link.feed(named("sensors/a", 3))
        r.link.feed(named("sensors/b", 3))
        r.link.feed(aliasOnly(3))
        assertEquals(listOf("sensors/a", "sensors/b", "sensors/b"), listOf(r.resolved(0), r.resolved(1), r.resolved(2)))
        assertNotSame(r.inbound.topics[0], r.inbound.topics[1])
    }

    @Test
    fun theHighestAliasWithinTheMaximumIsAccepted() {
        val r = live(5)
        r.link.feed(named("t/five", 5))
        r.link.feed(aliasOnly(5))
        assertEquals("t/five", r.resolved(1))
    }

    @Test
    fun anAliasPastTheMaximumClosesWithTopicAliasInvalid() {
        val r = live(5)
        r.link.feed(named("t/six", 6))
        assertEquals(V5.disconnect(ReasonCode.TopicAliasInvalid).hex(), r.written())
        assertTrue(r.link.isEnded)
        assertTrue(r.inbound.topics.isEmpty())
        val end = assertIs<InvalidTopicAlias>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(6, end.alias)
        assertEquals(5, end.maximum)
        assertEquals(ReasonCode.TopicAliasInvalid, end.code)
    }

    @Test
    fun withoutAMaximumNoAliasIsAccepted() {
        val r = live(0)
        r.link.feed(named("t/a", 1))
        assertEquals(V5.disconnect(ReasonCode.TopicAliasInvalid).hex(), r.written())
        assertIs<InvalidTopicAlias>(r.machines.verdict(End.WeReset(EndCode.None)))
    }

    @Test
    fun anAliasOnlyPublishNoNameWasSetForIsAProtocolError() {
        val r = live(10)
        r.link.feed(aliasOnly(4))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertTrue(r.link.isEnded)
        val end = assertIs<UnknownTopicAlias>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(4, end.alias)
        assertEquals(ReasonCode.ProtocolError, end.code)
    }

    @Test
    fun anAliasOfZeroIsAProtocolError() {
        val r = live(10)
        val packet = BufferFactory.Default.allocate(64)
        Mqtt5Publish.encodeInto(
            packet,
            Delivery.AtMostOnce,
            Retain.NotRetained,
            PublishTopic.Aliased(TopicAlias.of(1)),
            PublishProperties.None,
            "p".toReadBuffer(),
        )
        packet.resetForRead()
        // The property is 0x23 then two bytes: write 0 over them.
        var at = packet.position()
        while (packet[at].toInt() != 0x23) at++
        packet.set(at + 1, 0.toByte())
        packet.set(at + 2, 0.toByte())
        r.link.feed(packet)
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertIs<MalformedPacket>(r.machines.verdict(End.WeReset(EndCode.None)))
    }

    @Test
    fun aMappingDoesNotCarryOverToTheNextConnection() {
        val r = live(10)
        r.link.feed(named("sensors/a", 3))
        r.link.end(End.PeerFinished)
        r.open()
        r.link.feed(V5.connAck(com.ditchoom.mqtt.core.SessionPresent.Absent, 0xFFFF))
        r.link.feed(aliasOnly(3))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertIs<UnknownTopicAlias>(r.machines.verdict(End.WeReset(EndCode.None)))
    }
}
