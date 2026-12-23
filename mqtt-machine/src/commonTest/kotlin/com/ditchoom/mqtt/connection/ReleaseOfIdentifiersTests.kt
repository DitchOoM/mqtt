@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Limits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 3.1.1 `AlwaysResume` over a session the client holds nothing of: the server may hold the identifier of a QoS 2 message it got from the
 * lost half, and until PUBREL a PUBLISH under it is taken for a repetition and swallowed ([MQTT-4.3.3-2]). So PUBREL for every identifier
 * the client can use goes first, and each is answered with PUBCOMP ([MQTT-4.3.3-3]) before the first PUBLISH.
 */
class ReleaseOfIdentifiersTests {
    private val slots = Limits.Default.maxInFlightOps

    private fun pubRel(id: Int) = V311.ack(PacketType.PubRel, id, 0).hex()

    private fun pubComp(id: Int) = V311.ack(PacketType.PubComp, id, 0)

    private val everyPubRel = (1..slots).joinToString("") { pubRel(it) }

    @Test
    fun noPublishGoesOutBeforeEveryIdentifierIsAnswered() {
        val r = Rig(V311)
        val (_, id) = r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        assertEquals(everyPubRel, r.written(), "PUBREL for each identifier, in one write")
        for (n in 1 until slots) r.link.feed(pubComp(n))
        assertEquals("", r.written(), "one PUBCOMP is still missing")
        r.link.feed(pubComp(slots))
        assertEquals(V311.publish(Delivery.exactlyOnce(PacketId.of(id.value)), "t/a", "p").hex(), r.written())
    }

    @Test
    fun aPubCompTwiceDoesNotCountForAnother() {
        val r = Rig(V311)
        r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        r.written()
        for (n in 1 until slots) r.link.feed(pubComp(1))
        assertEquals("", r.written(), "the same identifier answered $slots times releases only one")
    }

    @Test
    fun aServerThatHoldsNoSessionHasNothingToRelease() {
        val r = Rig(V311)
        val (_, id) = r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Absent)
        assertEquals(V311.publish(Delivery.exactlyOnce(PacketId.of(id.value)), "t/a", "p").hex(), r.written())
    }

    /** The session is taken over without a QoS 2 publish: nothing is released, and QoS 0 and 1 go out at once. */
    @Test
    fun noQosTwoPublishMeansNoRelease() {
        val r = Rig(V311)
        val (_, id) = r.publish(QoS.AtLeastOnce)
        r.live(SessionPresent.Present)
        assertEquals(V311.publish(Delivery.atLeastOnce(PacketId.of(id.value)), "t/a", "p").hex(), r.written())
    }

    /** A QoS 1 publish behind a QoS 2 one waits for it, as the queue's order says; one before it goes at once; an acknowledgement never waits. */
    @Test
    fun qosOneBeforeTheFirstQosTwoGoesAtOnceAndBehindItWaits() {
        val r = Rig(V311)
        val (_, one) = r.publish(QoS.AtLeastOnce)
        val (_, two) = r.publish(QoS.ExactlyOnce)
        val (_, later) = r.publish(QoS.AtLeastOnce)
        r.live(SessionPresent.Present)
        assertEquals(
            V311.publish(Delivery.atLeastOnce(PacketId.of(one.value)), "t/a", "p").hex() + everyPubRel,
            r.written(),
            "the QoS 1 before it, then the release; the QoS 2 and the QoS 1 behind it wait",
        )
        for (n in 1..slots) r.link.feed(pubComp(n))
        assertEquals(
            V311.publish(Delivery.exactlyOnce(PacketId.of(two.value)), "t/a", "p").hex() +
                V311.publish(Delivery.atLeastOnce(PacketId.of(later.value)), "t/a", "p").hex(),
            r.written(),
        )
    }

    /** A network that failed in that round trip is asked again; a server that never answers is not asked a third time, and nothing is wiped. */
    @Test
    fun aLinkThatEndsBeforeTheAnswerReleasesAgainAndThenEndsTheQosTwoPublishesKeepingTheSession() {
        val r = Rig(V311)
        val (op, _) = r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        r.link.lose()
        assertEquals(SessionStart.Resume, r.machines.atServer.connectStart)
        r.live(SessionPresent.Present)
        assertEquals(everyPubRel, r.written(), "owed again on the next link")
        r.link.lose()
        assertEquals(
            SessionStart.Resume,
            r.machines.atServer.connectStart,
            "the session is kept: nothing is wiped for a release that failed",
        )
        assertEquals(MqttOutcome.NOT_SENT_RELEASE_FAILED, op.rec.settled?.kind)
        assertEquals(listOf(2), r.inbound.releaseFailures)
    }

    @Test
    fun anAnsweredReleaseIsNotOwedOnTheNextLink() {
        val r = Rig(V311)
        r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        for (n in 1..slots) r.link.feed(pubComp(n))
        r.written()
        assertEquals(listOf(slots), r.inbound.releases)
        r.link.lose()
        r.live(SessionPresent.Present)
        assertTrue(!r.written().contains(everyPubRel), "the identifiers are released once for a session")
    }

    @Test
    fun aServerThatNeverAnswersEndsTheLinkAsAHandshakeUnanswered() {
        val r = Rig(V311)
        r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        r.link.advance(15.seconds.inWholeNanoseconds)
        assertTrue(r.link.isEnded)
        assertEquals(LossKind.HandshakeUnanswered, assertIs<End.Lost>(r.machines.verdict(End.WeReset(EndCode.None))).why)
    }

    @Test
    fun aCloseDoesNotWaitForTheReleaseAndIsNoFailedTry() {
        val r = Rig(V311)
        r.publish(QoS.ExactlyOnce)
        r.live(SessionPresent.Present)
        r.written()
        r.submit(RecDisconnect(r.machines))
        assertEquals(V311.disconnect(Unit).hex(), r.written())
        r.link.lose()
        r.live(SessionPresent.Present)
        assertEquals(SessionStart.Resume, r.machines.atServer.connectStart, "our own DISCONNECT is not a try that failed")
    }

    /**
     * The other half of what the client lost: what the server held for it. A PUBREL for a message the client has no record of is answered
     * with PUBCOMP and delivers nothing ([MQTT-4.3.3-3]); a PUBLISH it has no record of is a new message, also with DUP, so the application
     * may see one twice when the record was lost between its handling and the server's PUBREC.
     */
    @Test
    fun whatTheServerSendsAgainOfTheLostHalfIsAnsweredAsTheSpecSays() {
        val r = Rig(V311)
        r.live(SessionPresent.Present)
        r.link.feed(V311.ack(PacketType.PubRel, 9, 0))
        assertEquals(V311.ack(PacketType.PubComp, 9, 0).hex(), r.written())
        assertEquals(0, r.inbound.ordered.size, "handled before, so nothing is delivered again")
        r.link.feed(V311.publish(Delivery.exactlyOnce(PacketId.of(5)).redelivered(), "t/a", "again"))
        assertEquals(1, r.inbound.ordered.size, "no record of it: a new message")
        r.settle(
            r.inbound.ordered
                .single()
                .first,
        )
        assertEquals(V311.ack(PacketType.PubRec, 5, 0).hex(), r.written())
    }
}
