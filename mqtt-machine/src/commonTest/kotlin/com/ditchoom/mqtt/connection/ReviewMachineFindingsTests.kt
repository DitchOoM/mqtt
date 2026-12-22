package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The machine-level findings of the review of c8a0f5b (mqtt-review-c8a0f5b-2026-12-21.md), each red before its fix. */
abstract class ReviewMachineFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun pub(delivery: Delivery) = proto.publish(delivery, "t/a", "p")

    private fun ack(
        type: PacketType,
        id: Int,
    ) = proto.ack(type, id, 0)

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    // ── 2: an acknowledged QoS 1 id is free again; a new message under it is not a redelivery ────────────────────────

    @Test
    fun aQos1PacketIdReusedByTheBrokerAfterItsPubAckRunsTheHandler() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q1(5)))
        r.settle(r.inbound.ordered[0].first)
        assertEquals(ack(PacketType.PubAck, 5).hex(), r.written(), "message X is acknowledged")
        r.link.lose() // the broker's next message under id 5 never reached us
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q1(5).redelivered())) // the broker resends Y, a different message, under the freed id
        assertEquals(2, r.inbound.ordered.size, "Y reaches the handler")
    }

    // ── 3: Session Present = 1 where this client has no session [MQTT-3.2.2-4] ─────────────────────────────────────

    /** The CONNECT flags byte, as a number: fixed header (2 bytes here), protocol name (6), level (1), then the flags. */
    private fun connectFlags(hex: String) = hex.substring(18, 20).toInt(16)

    private val cleanStartBit = 0x02

    @Test
    fun aSessionPresentAfterACleanStartConnectClosesTheLinkEvenOnAClientThatHasLived() {
        val r = Rig(proto, start = SessionStart.Clean)
        r.live()
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        assertTrue(r.link.hasRefused, "a clean start never has a session present")
    }

    // ── 6: a QoS 2 message whose link ended mid-handler runs its handler once [QoS 2 owner decision] ──────────────

    private fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

    @Test
    fun aQos2RedeliveryOfAMessageStillInItsHandlerDoesNotRunTheHandlerAgainAndIsAcknowledgedWhenItFinishes() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q2(5)))
        val first = r.inbound.ordered[0].first
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q2(5).redelivered()))
        assertEquals(1, r.inbound.ordered.size, "the handler does not run a second time")
        assertEquals("", r.written(), "not acknowledged while it is handled")
        r.settle(first)
        assertEquals(ack(PacketType.PubRec, 5).hex(), r.written(), "the late settle answers the redelivery")
    }

    @Test
    fun aQos2HandlerThatFinishesBeforeTheRedeliveryComesIsAcknowledgedFromItsRecord() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q2(5)))
        val first = r.inbound.ordered[0].first
        r.link.lose()
        r.machines.places.settle(first, com.ditchoom.sansio.Settlement.Done)
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q2(5).redelivered()))
        assertEquals(1, r.inbound.ordered.size, "the handler does not run a second time")
        assertEquals(ack(PacketType.PubRec, 5).hex(), r.written())
    }

    // ── a settle that arrives while the link's places are dropped is owned by somebody (3.1.1 and 5.0 §4.3.3, §4.6) ──

    /** The handler settles at the first moment after its place was dropped: the interleaving, forced. */
    private fun settledAsItsPlaceIsDropped(how: Settlement) {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q2(5)))
        val first = r.inbound.ordered[0].first
        r.machines.places.dropPlaces { id, qos, was ->
            r.machines.places.dropped(id, qos, was)
            assertEquals(Settle.Settled, r.machines.places.settle(first, how), "the settle is not lost")
        }
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q2(5).redelivered()))
        assertEquals(1, r.inbound.ordered.size, "the handler does not run a second time")
        val reason = if (how == Settlement.Done) 0 else 0x80
        assertEquals(proto.ack(PacketType.PubRec, 5, reason).hex(), r.written(), "the redelivery is acknowledged from it")
        r.link.feed(pub(q1(6)))
        r.settle(r.inbound.ordered[1].first)
        assertEquals(ack(PacketType.PubAck, 6).hex(), r.written(), "and later messages are acknowledged too")
    }

    @Test
    fun aQos2SettleInTheMomentItsPlaceIsDroppedAnswersTheRedelivery() = settledAsItsPlaceIsDropped(Settlement.Done)

    @Test
    fun aQos2FailureInTheMomentItsPlaceIsDroppedAnswersTheRedelivery() = settledAsItsPlaceIsDropped(Settlement.Abandoned)

    /** A broker that sends PUBREL before any PUBREC (3.1.1 and 5.0 §4.3.3) must not leave a place nobody settles. */
    @Test
    fun aPubRelForARedeliveryStillInItsHandlerDoesNotStopLaterAcknowledgements() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q2(5)))
        val first = r.inbound.ordered[0].first
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q2(5).redelivered()))
        r.link.feed(ack(PacketType.PubRel, 5))
        r.link.feed(pub(q1(6)))
        r.written()
        r.settle(first)
        r.settle(r.inbound.ordered[1].first)
        assertEquals(ack(PacketType.PubRec, 5).hex() + ack(PacketType.PubAck, 6).hex(), r.written())
    }

    // ── suspicion: a PUBREC read before the resend reaches its op must not make two PUBRELs ─────────────────────

    @Test
    fun aPubRecReadWithTheConnAckOfAResumedLinkIsAnsweredByOnePubRel() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        val (_, id) = r.publish(QoS.ExactlyOnce)
        r.written()
        r.link.lose()
        r.open()
        // CONNACK and PUBREC arrive in one read: the PUBREC is handled before the resend loop reaches the message.
        r.link.feed(
            bytes {
                it.write(proto.connAck(SessionPresent.Present, 0xFFFF))
                it.write(ack(PacketType.PubRec, id.value))
            },
        )
        assertEquals(ack(PacketType.PubRel, id.value).hex(), r.written(), "one PUBREL, not one from the resend and one from the PUBREC")
    }
}

class Mqtt311ReviewMachineFindingsTest : ReviewMachineFindingsTests<Unit>(V311)

class Mqtt5ReviewMachineFindingsTest : ReviewMachineFindingsTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)

/** The findings that need 5.0's Receive Maximum (3.1.1 has no such limit). */
class Mqtt5ReviewMachineLimitsTest {
    /** The CONNECT flags byte of a CONNECT with a 1-byte remaining length. */
    private fun connectFlags(hex: String) = hex.substring(18, 20).toInt(16)

    private val cleanStartBit = 0x02

    @Test
    fun aSessionPresentOnAClientThatNeverHadAnAcceptedLinkClosesTheLinkAndSendsNothing() {
        val r = Rig(V5, start = SessionStart.Resume)
        r.open()
        val (_, id) = r.publish(QoS.ExactlyOnce)
        r.link.feed(V5.connAck(SessionPresent.Present, 0xFFFF))
        assertTrue(r.link.hasRefused, "the client reads no more of the link")
        assertFalse(r.written().contains(pub(Delivery.exactlyOnce(id)).hex()), "no PUBLISH goes out")
    }

    @Test
    fun theConnectAfterThatViolationIsCleanAndTheOneAfterAnAcceptedLinkIsAsConfigured() {
        val r = Rig(V5, start = SessionStart.Resume)
        r.open()
        r.link.feed(V5.connAck(SessionPresent.Present, 0xFFFF))
        assertEquals(cleanStartBit, connectFlags(r.openRaw()) and cleanStartBit, "Clean Start = 1 after the violation")
        r.link.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
        r.link.lose()
        assertEquals(0, connectFlags(r.openRaw()) and cleanStartBit, "back to the configured Clean Start = 0")
    }

    private val proto = V5

    private fun pub(delivery: Delivery) = proto.publish(delivery, "t/a", "p")

    private fun ack(
        type: PacketType,
        id: Int,
    ) = proto.ack(type, id, 0)

    // ── 4: a resend stalled on Receive Maximum still sends the PUBREL that frees the quota ─────────────────────────

    @Test
    fun aResendStalledOnReceiveMaximumStillWritesThePubRelOfTheOneThatWasAnswered() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        val (_, first) = r.publish(QoS.ExactlyOnce)
        r.publish(QoS.ExactlyOnce)
        r.written()
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 1))
        assertEquals(pub(Delivery.exactlyOnce(first).redelivered()).hex(), r.written(), "the first is resent, the second waits for quota")
        r.link.feed(ack(PacketType.PubRec, first.value))
        assertEquals(ack(PacketType.PubRel, first.value).hex(), r.written(), "its PUBREL is not held back by the stalled resend")
    }

    // ── 7: a QoS 0 message the lane took in while online is not kept through a link loss ────────────────────────

    @Test
    fun aQos0MessageQueuedBehindABlockedQos1IsNotSentOfflineWhenTheLinkIsLost() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live(receiveMaximum = 1)
        r.publish(QoS.AtLeastOnce) // A: written, takes the one quota
        r.publish(QoS.AtLeastOnce) // B: blocked on the quota
        val (c, _) = r.publish(QoS.AtMostOnce) // C: behind B
        r.written()
        r.link.lose()
        assertEquals(MqttOutcome.NOT_SENT_OFFLINE, c.rec.settled?.kind, "C is told it was not sent")
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 1))
        assertFalse(r.written().contains(pub(Delivery.AtMostOnce).hex()), "C is not written on the next link")
    }

    // ── suspicion: a resend stalled on quota must not stop the keep alive (the wake time stayed in the past) ────

    @Test
    fun aResendStalledOnReceiveMaximumStillPingsAtTheKeepAliveAndTheNextWakeIsAhead() {
        val r = Rig(proto, keepAlive = 10, start = SessionStart.Resume)
        r.live()
        r.publish(QoS.ExactlyOnce)
        r.publish(QoS.ExactlyOnce)
        r.written()
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 1))
        r.written()
        r.link.advance(10_000_000_000)
        assertEquals(proto.pingReq().hex(), r.written(), "PINGREQ goes out although a resend waits for quota")
        val next = r.link.flush()
        val ahead = next.fold({ false }, { it.raw > r.clock.now().raw }, { false }, { false })
        assertTrue(ahead, "the next wake is ahead of now, not already past: $next")
    }

    // ── suspicion: an op acked while its resend waits, then reused, must not be written as a resend ────────────

    @Test
    fun aPooledOpAckedWhileItsResendWaitedAndThenReusedIsNotWrittenAsAResend() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        val (_, xId) = r.publish(QoS.AtLeastOnce)
        val (_, zId) = r.publish(QoS.AtLeastOnce)
        val (y, yId) = r.publish(QoS.AtLeastOnce)
        r.written()
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 1)) // x is resent; z and y wait for quota
        r.written()
        r.link.feed(ack(PacketType.PubAck, yId.value)) // y is answered before its resend: finished, free to be reused
        y.reuse(proto.publishBody("t/a", "q", QoS.AtLeastOnce), QoS.AtLeastOnce)
        r.submit(y)
        r.link.feed(ack(PacketType.PubAck, xId.value)) // quota is free: z's resend goes, and nothing else
        assertEquals(pub(Delivery.atLeastOnce(zId).redelivered()).hex(), r.written(), "the reused op waits its turn as a new message")
    }
}
