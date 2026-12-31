@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The findings of the review of c8a0f5b that need a 5.0 server's CONNACK limits, each red before its fix. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReviewLimitsFindingsTests {
    private val none = ConnAckProperties.None
    private val topic = TopicName.of("rv/t")

    private fun connAck(
        properties: ConnAckProperties,
        present: SessionPresent = SessionPresent.Absent,
    ): ReadBuffer = bytes { Mqtt5ConnAck(present, ReasonCode.Success, properties).encodeInto(it) }

    // ── 5: a QoS 2 resend refused by the new link's limits keeps its packet id: the broker may still hold it ──────

    @Test
    fun aQos2ResendRefusedByTheNewLinksLimitsKeepsItsPacketIdAwayFromLaterMessages() =
        runTest {
            val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 2))
            val r = ClientRig(V5, this, settings)
            r.live(connAck = connAck(none))
            backgroundScope.launch { r.mqtt.publishTracked(topic, payload("first"), Confirmed.ExactlyOnce, Retain.NotRetained) }
            r.step()
            val heldId = r.publishId(r.packets().single(), "rv/t")
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            // The broker kept id [heldId] (its PUBREC was lost); this link takes QoS 1 at most, so the resend is refused.
            r.reconnect(SessionPresent.Present, connAck(none.withMaximumQoS(QoS.AtLeastOnce), SessionPresent.Present))
            assertTrue(r.packets().isEmpty(), "no resend")
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present, connAck(none, SessionPresent.Present))
            r.packets()
            // Enough later messages to take every packet identifier the session numbers.
            val used = ArrayList<Int>()
            repeat(3 * (ClientCore.CONTROL_PLACES + 2)) { i ->
                backgroundScope.launch { r.mqtt.publishTracked(topic, payload("m$i"), Confirmed.ExactlyOnce, Retain.NotRetained) }
                r.step()
                for (p in r.packets()) {
                    if (p.startsWith("3")) {
                        val id = r.publishId(p, "rv/t")
                        used += id
                        r.feed(V5.ack(PacketType.PubRec, id, 0))
                        r.packets() // its PUBREL
                        r.feed(V5.ack(PacketType.PubComp, id, 0))
                    }
                }
            }
            assertTrue(used.isNotEmpty(), "later messages were written")
            assertTrue(heldId !in used, "id $heldId, which the broker may hold for the first message, is not used again: $used")
        }

    // ── 9 (the part that needs no change in the session): a message that waits for quota is not claimed yet ─────────

    @Test
    fun aMessageBlockedOnReceiveMaximumCanStillBeTakenBack() =
        runTest {
            val r = ClientRig(V5, this)
            r.live(connAck = connAck(none.withReceiveMaximum(ReceiveMaximum.of(1))))
            val a = backgroundScope.launchAnswer { r.mqtt.publishTracked(topic, payload("A"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            val b = backgroundScope.launchAnswer { r.mqtt.publishTracked(topic, payload("B"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            r.step()
            assertEquals(1, r.packets().size, "A is written, B waits for the quota")
            assertEquals(Cancellation.Cancelled, b().cancel(), "B was never written")
            assertEquals(Cancellation.TooLate, a().cancel(), "A is out")
        }

    // ── suspicion: the Message Expiry clock starts when the client accepts the message (decision pinned) ───────────

    @Test
    fun theTimeACallerWaitsForAPlaceDoesNotCountAgainstTheMessagesExpiry() =
        runTest {
            val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))
            val r = ClientRig(V5, this, settings)
            r.live(connAck = connAck(none))
            r.mqtt.publishTracked(topic, payload("one"), Confirmed.AtLeastOnce, Retain.NotRetained)
            r.step()
            val first = r.packets().single()
            val expiring = PublishProperties.None.withMessageExpiry(Interval.seconds(10))
            backgroundScope.launch {
                (r.mqtt as Mqtt5<*>).core.publish(topic, payload("two"), QoS.AtLeastOnce, Retain.NotRetained, Until.Placed, expiring)
            }
            r.step()
            r.clock.advance(60_000_000_000) // the second caller waits a minute for a place: it is not the client's message yet
            r.step()
            r.feed(V5.ack(PacketType.PubAck, r.publishId(first, "rv/t"), 0))
            val second = r.packets().single()
            assertTrue(second.contains("020000000a"), "written with its whole 10 seconds: $second")
        }
}
