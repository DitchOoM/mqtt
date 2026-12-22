package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.client.MalformedPacket
import com.ditchoom.mqtt.client.connAckWithoutSubscriptionIds
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * MQTT 5.0 §3.3.2.3.8: a PUBLISH's Subscription Identifier is 1 to 268,435,455 (§3.8.2.1.2: a variable byte integer, at most
 * four bytes, §1.5.5); 0 is a Protocol Error. The client closes the link for one outside that range, typed, and routes nothing.
 */
class SubscriptionIdViolationTests {
    private fun live(): Rig<com.ditchoom.mqtt.v5.DisconnectReason> = Rig(V5).also { it.live() }

    /** A QoS 0 PUBLISH to "t" with payload "p" whose property block is [properties] (the bytes after the property length). */
    private fun publish(vararg properties: Int): ReadBuffer =
        bytes { out ->
            val remaining = 2 + 1 + vbiSize(properties.size) + properties.size + 1
            out.writeByte(0x30.toByte())
            out.writeByte(remaining.toByte())
            out.writeByte(0)
            out.writeByte(1)
            out.writeByte('t'.code.toByte())
            out.writeByte(properties.size.toByte())
            for (b in properties) out.writeByte(b.toByte())
            out.writeByte('p'.code.toByte())
        }

    private fun vbiSize(n: Int): Int = if (n < 128) 1 else error("test packets keep their properties short")

    private fun Rig<*>.violated(): MalformedPacket = assertIs<MalformedPacket>(machines.verdict(End.WeReset(EndCode.None)))

    @Test
    fun anIdentifierOfZeroIsAProtocolErrorAndNothingIsDelivered() {
        val r = live()
        r.link.feed(publish(0x0B, 0x00))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertTrue(r.link.hasRefused)
        assertTrue(r.inbound.topics.isEmpty())
        val end = r.violated()
        assertEquals(ReasonCode.ProtocolError.wire, end.code.wire)
        val failure = assertIs<DecodeFailure.InvalidPropertyValue>(end.failure)
        assertEquals(11, failure.identifier)
        assertEquals(0L, failure.value)
    }

    @Test
    fun anIdentifierOfZeroAfterValidOnesIsStillAProtocolError() {
        val r = live()
        r.link.feed(publish(0x0B, 0x01, 0x0B, 0x00))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertTrue(r.inbound.topics.isEmpty())
        assertEquals(ReasonCode.ProtocolError.wire, r.violated().code.wire)
    }

    @Test
    fun anIdentifierPastWhatTheCallerKeepsIsStillChecked() {
        // Seventeen valid identifiers (more than a lookup keeps; the PUBLISH is then matched by topic), then a 0.
        val r = live()
        val ids = IntArray(36) { if (it % 2 == 0) 0x0B else 0x01 }
        ids[34] = 0x0B
        ids[35] = 0x00
        r.link.feed(publish(*ids))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertTrue(r.inbound.topics.isEmpty())
    }

    @Test
    fun anIdentifierOfFiveBytesIsAMalformedPacket() {
        val r = live()
        r.link.feed(publish(0x0B, 0x80, 0x80, 0x80, 0x80, 0x01))
        assertEquals(V5.disconnect(ReasonCode.MalformedPacket).hex(), r.written())
        assertTrue(r.inbound.topics.isEmpty())
        val end = r.violated()
        assertEquals(ReasonCode.MalformedPacket.wire, end.code.wire)
        assertIs<DecodeFailure.InvalidVariableByteInteger>(end.failure)
    }

    @Test
    fun theLargestIdentifierIsAccepted() {
        val r = live()
        r.link.feed(publish(0x0B, 0xFF, 0xFF, 0xFF, 0x7F))
        assertEquals(1, r.inbound.topics.size)
        assertTrue(!r.link.isEnded)
    }

    @Test
    fun theIdentifiersTheOneWalkFoundGoOnWithTheMessage() {
        val r = live()
        r.link.feed(publish(0x0B, 0x05, 0x0B, 0xFF, 0xFF, 0xFF, 0x7F))
        r.link.feed(publish())
        // More than the machine keeps: matched by topic, as unreadable.
        r.link.feed(publish(*IntArray(2 * (CarriedIds.MAX + 1)) { if (it % 2 == 0) 0x0B else 0x01 }))
        assertEquals(listOf(listOf(5, 268_435_455), emptyList(), null), r.inbound.carried)
    }

    @Test
    fun anIdentifierOfZeroIsAViolationEvenWhenTheServerAnnouncedNoIdentifiers() {
        // §3.2.2.3.12: Subscription Identifiers Available 0 means the client does not route by them, not that 0 is allowed.
        val r = Rig(V5)
        r.open()
        r.link.feed(connAckWithoutSubscriptionIds())
        r.link.feed(publish(0x0B, 0x00))
        assertEquals(V5.disconnect(ReasonCode.ProtocolError).hex(), r.written())
        assertTrue(r.inbound.topics.isEmpty())
    }
}
