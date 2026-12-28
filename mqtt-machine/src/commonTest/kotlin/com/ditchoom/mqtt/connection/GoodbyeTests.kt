package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How a client leaves a link it has a last word on: DISCONNECT, then the end of our stream, then the server closes (5.0 sections 3.14.4
 * and 4.13). The link is not cut after the write, which could overtake it, and a server that does not answer is waited for a bounded time.
 */
class GoodbyeTests {
    /** A way for the server to break a rule, and the reason our DISCONNECT gives. */
    private class Breach(
        val reason: DisconnectReason,
        val start: SessionStart = SessionStart.Resume,
        val sends: () -> com.ditchoom.buffer.ReadBuffer,
    )

    private val breaches =
        listOf(
            Breach(ReasonCode.MalformedPacket) {
                bytes {
                    it.writeByte(0)
                    it.writeByte(0)
                }
            },
            Breach(ReasonCode.ProtocolError) { V5.ack(PacketType.PubAck, 7, 0) },
            // AUTH for a client that asked for no enhanced authentication (section 4.12).
            Breach(ReasonCode.ProtocolError) {
                bytes {
                    it.writeByte(0xF0.toByte())
                    it.writeByte(0)
                }
            },
            Breach(ReasonCode.ReceiveMaximumExceeded) {
                bytes { out -> for (id in 1..2) out.write(V5.publish(Delivery.atLeastOnce(PacketId.of(id)), "t/a", "x")) }
            },
        )

    private fun Rig<DisconnectReason>.verdict() = machines.verdict(End.WeReset(EndCode.None))

    @Test
    fun aViolationOn5SaysItsReasonAndTheLinkIsFinishedNotCut() {
        for (breach in breaches) {
            val r = Rig(V5, window = 1)
            r.live()
            r.link.feed(breach.sends())
            val written = r.link.writtenHex()
            assertTrue(written.startsWith(V5.disconnect(breach.reason).hex()), "$written for ${breach.reason}")
            assertTrue(written.contains("Finished"), "our stream ends after it: $written")
            assertFalse(r.link.isEnded, "the link is left for the server to close: ${breach.reason}")
            r.link.finish()
            assertTrue(r.link.isEnded)
            assertIs<MqttViolation>(r.verdict())
        }
    }

    @Test
    fun aViolationInTheConnAckSaysItsReasonToo() {
        val r = Rig(V5, start = SessionStart.Clean)
        r.open()
        r.link.feed(V5.connAck(SessionPresent.Present, 0xFFFF))
        assertTrue(r.link.writtenHex().startsWith(V5.disconnect(ReasonCode.ProtocolError).hex()))
        assertFalse(r.link.isEnded)
    }

    @Test
    fun aServerThatDoesNotCloseAfterItIsCutAtTheCloseLimit() {
        val r = Rig(V5)
        r.live()
        r.link.feed(breaches.first().sends())
        r.link.advance(CLOSE_WITHIN - 1)
        assertFalse(r.link.isEnded)
        r.link.advance(1)
        assertTrue(r.link.isEnded)
        assertIs<MqttViolation>(r.verdict())
    }

    /** The server reads nothing, so there is no room for the DISCONNECT at all. */
    @Test
    fun aServerThatDoesNotReadIsCutAtTheCloseLimit() {
        val r = Rig(V5)
        r.session.driven.opened(LinkInfo.ByteStream, LaneWake { }, r.clock.now())
        val link = MachineHarness(r.session.driven, r.clock, 1 shl 16, 1 shl 16)
        link.room(r.wire.connectSize(r.wire.firstStart))
        link.writtenHex()
        link.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
        link.feed(breaches.first().sends())
        assertEquals("", link.writtenHex())
        assertFalse(link.isEnded)
        link.advance(CLOSE_WITHIN)
        assertTrue(link.isEnded)
    }

    /**
     * 3.1.1 [MQTT-4.8.0-1] closes the connection for a broken rule. DISCONNECT has no reason there and means a clean end, for which the
     * server drops the Will ([MQTT-3.1.2-10]): nothing is written.
     */
    @Test
    fun aViolationOn311ClosesTheLinkWithoutACleanGoodbye() {
        val r = Rig(V311)
        r.live()
        r.link.feed(V311.ack(PacketType.PubAck, 7, 0))
        assertEquals("", r.link.writtenHex())
        assertTrue(r.link.isEnded)
    }

    private companion object {
        /** The rig's close limit. */
        const val CLOSE_WITHIN = 5_000_000_000L
    }
}
