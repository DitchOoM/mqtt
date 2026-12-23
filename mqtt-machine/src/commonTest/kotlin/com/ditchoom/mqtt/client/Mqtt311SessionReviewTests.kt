package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Will
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The wipe of a stale 3.1.1 session and the clean connect at close, as the review of ad9172b found them; each red before its fix. */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt311SessionReviewTests {
    private fun flags(connect: String) = connect.substring(18, 20).toInt(16)

    private fun MachineHarness.takeFlags() = flags(writtenHex())

    /** Every state the client enters from here on, as it enters it. */
    private fun TestScope.statesOf(r: ClientRig<Unit>): List<SessionState> {
        val states = ArrayList<SessionState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.mqtt.state.collect { states += it } }
        return states
    }

    private fun TestScope.rig(
        reconnect: Reconnect = MqttReconnect.Default,
        connect: (Mqtt311Connect) -> Mqtt311Connect = { it },
    ) = ClientRig(
        V311,
        this,
        MqttSettings.Default.withReconnect(reconnect),
        automatic = true,
        connect311 = connect,
    )

    private fun ClientRig<Unit>.answer(
        link: MachineHarness,
        present: SessionPresent,
    ) {
        link.feed(V311.connAck(present, 0xFFFF))
        step()
    }

    /** The CONNACK of a link of the wipe, which the client then finishes and the broker closes (3.1.1 [MQTT-3.14.4-1]). */
    private fun ClientRig<Unit>.answerOfTheWipe(
        link: MachineHarness,
        present: SessionPresent,
    ) {
        answer(link, present)
        link.finish()
        step()
    }

    /**
     * 3.1.1 [MQTT-3.1.2-8] and [MQTT-3.14.4-3]: only a DISCONNECT the broker has read keeps it from publishing the Will. A link that
     * is cut right after it may lose it, so the wipe finishes its links in order.
     */
    @Test
    fun aLinkOfTheWipeIsFinishedNotCutSoItsDisconnectArrives() =
        runTest {
            val r = rig(Reconnect.Never) { it.withWill(will) }
            r.start()
            val first = r.transport.open()
            r.answer(first, SessionPresent.Present)
            assertTrue(first.writtenHex().contains("e000"), "DISCONNECT is written")
            assertFalse(first.isEnded, "and the link waits for the broker to close it")
            first.finish()
            r.step()
            assertEquals(CLEAN, r.transport.open().takeFlags())
        }

    /** A broker that never closes the finished link is waited for no longer than close may take. */
    @Test
    fun aBrokerThatDoesNotCloseALinkOfTheWipeIsNotWaitedForForever() =
        runTest {
            val r = rig(Reconnect.Never)
            r.start()
            val first = r.transport.open()
            r.answer(first, SessionPresent.Present)
            assertFalse(first.isEnded)
            r.transport.advance(MqttSettings.Default.closeWithin.inWholeNanoseconds)
            r.step()
            assertTrue(first.isEnded)
            assertEquals(CLEAN, r.transport.open().takeFlags())
        }

    /** 3.1.1 [MQTT-3.2.2-1]: a server that accepts Clean Session = 1 must set Session Present to 0. */
    @Test
    fun mqtt_3_2_2_1_aSessionPresentOnTheCleanConnectThatWipesIsAViolationNotAnotherWipe() =
        runTest {
            val r = rig()
            r.start()
            r.answerOfTheWipe(r.transport.open(), SessionPresent.Present)
            val wipe = r.transport.open()
            assertEquals(CLEAN, wipe.takeFlags())
            r.answer(wipe, SessionPresent.Present)
            assertIs<SessionPresentAfterCleanStart>(r.closed?.last)
            assertEquals(2, r.transport.dials)
        }

    /** 3.1.1 [MQTT-3.1.3-7]: a zero-byte client id needs Clean Session = 1, else the server refuses it (section 3.1.3.1, code 0x02). */
    @Test
    fun mqtt_3_1_3_7_anEmptyClientIdIsAlwaysCleanAndCloseNeedsNoSecondConnection() =
        runTest {
            val r = rig { Mqtt311Connect("").withKeepAlive(it.keepAlive) }
            r.start()
            val first = r.transport.open()
            assertEquals(CLEAN, first.takeFlags())
            r.answer(first, SessionPresent.Absent)
            first.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            val second = r.transport.open()
            assertEquals(CLEAN, second.takeFlags(), "and on every reconnect")
            r.answer(second, SessionPresent.Absent)
            r.mqtt.close()
            r.step()
            second.finish()
            r.step()
            assertEquals(End.WeFinished, r.closed?.last)
            assertEquals(2, r.transport.dials)
        }

    /** The wipe is one connect to the user: no backoff, no attempt used, no Waiting shown, and it needs no reconnect plan. */
    @Test
    fun theWipeIsPartOfOneConnectAndWorksWithReconnectNever() =
        runTest {
            val r = rig(Reconnect.Never)
            val states = statesOf(r)
            r.start()
            r.answerOfTheWipe(r.transport.open(), SessionPresent.Present)
            r.answerOfTheWipe(r.transport.open(), SessionPresent.Absent)
            val kept = r.transport.open()
            assertEquals(0, kept.takeFlags())
            r.answer(kept, SessionPresent.Absent)
            assertEquals(BrokerSession.Fresh, assertIs<MqttConnection.Connected>(r.mqtt.connection.value).session)
            assertEquals(emptyList(), states.filterIsInstance<SessionState.Waiting>())
            assertEquals(listOf(1), states.filterIsInstance<SessionState.Connecting>().map { it.attempt })
        }

    /** A dial of the wipe that fails is what the connect failed with, not the link before it. */
    @Test
    fun aDialOfTheWipeThatIsRefusedIsWhatTheUserSees() =
        runTest {
            val r = rig(Reconnect.Never)
            r.start()
            r.answerOfTheWipe(r.transport.open(), SessionPresent.Present)
            r.transport.refuse(OfflineNow)
            r.step()
            assertEquals(OfflineNow, r.closed?.last)
        }

    /** A clean link lost before its CONNACK is an ordinary lost link: the plan dials again, still clean. */
    @Test
    fun aWipeLinkThatIsLostIsRetriedCleanByThePlan() =
        runTest {
            val r = rig()
            r.start()
            r.answerOfTheWipe(r.transport.open(), SessionPresent.Present)
            r.transport.open().lose()
            r.step()
            assertEquals(End.Lost(LossKind.Other).toString(), assertIs<SessionState.Waiting>(r.mqtt.state.value).last.toString())
            r.clock.advance(60_000_000_000)
            r.step()
            assertEquals(CLEAN, r.transport.open().takeFlags())
        }

    /** Close asked while the wipe is under way: the wipe goes no further, and the clean connection of close does its work. */
    @Test
    fun aCloseDuringTheWipeEndsInOrder() =
        runTest {
            val r = rig()
            r.start()
            val first = r.transport.open()
            r.mqtt.close()
            r.answerOfTheWipe(first, SessionPresent.Present)
            val clean = r.transport.open()
            assertEquals(CLEAN, clean.takeFlags())
            r.answer(clean, SessionPresent.Absent)
            clean.finish()
            r.step()
            assertEquals(End.WeFinished, r.closed?.last)
            assertEquals(2, r.transport.dials)
        }

    /** 3.1.1 sections 3.1.2.4 and 3.2.2.2: a kept session the app asked for is taken over, with what the broker queued for it; the identifiers it may hold are released first. */
    @Test
    fun alwaysResumeTakesOverTheSessionOfAnEarlierProcessAndWhatItQueued() =
        runTest {
            val r = rig { it.withSessionPolicy(SessionPolicy.AlwaysResume) }
            r.live(SessionPresent.Present)
            assertEquals(BrokerSession.Kept, assertIs<MqttConnection.Connected>(r.mqtt.connection.value).session)
            assertEquals(
                (1..1024).map { r.ack(PacketType.PubRel, it) },
                r.packets(),
                "every identifier the broker may hold is released first",
            )
            r.publishIn(ClientRig.q1(7).redelivered(), "t/a", "queued")
            assertEquals(listOf(r.ack(PacketType.PubAck, 7)), r.packets(), "acknowledged, as any message no subscription matches")
            assertEquals(1L, r.mqtt.unmatched)
        }

    private val will = Mqtt311Will.Message(TopicName.of("gone"), ClientRig.payload("bye"), QoS.AtMostOnce, Retain.NotRetained)

    /** 3.1.1 section 3.1.2.5: the Will is published when a connection that carried it breaks; the clean connects are not the client's life. */
    @Test
    fun theCleanConnectsOfTheWipeAndOfCloseCarryNoWill() =
        runTest {
            val r = rig(Reconnect.Never) { it.withWill(will) }
            r.start()
            val first = r.transport.open()
            assertEquals(WILL, first.takeFlags())
            r.answerOfTheWipe(first, SessionPresent.Present)
            val wipe = r.transport.open()
            assertEquals(CLEAN, wipe.takeFlags(), "no Will on the wipe")
            r.answerOfTheWipe(wipe, SessionPresent.Absent)
            val kept = r.transport.open()
            assertEquals(WILL, kept.takeFlags(), "the session's own link has it")
            r.answer(kept, SessionPresent.Absent)
            r.mqtt.close()
            r.step()
            kept.finish()
            r.step()
            assertEquals(CLEAN, r.transport.open().takeFlags(), "no Will on the clean connect at close")
        }

    /** A clean session the app asked for keeps its Will: only the library's own clean connects leave it out. */
    @Test
    fun aCleanConnectTheAppAskedForKeepsItsWill() =
        runTest {
            val r = rig(Reconnect.Never) { Mqtt311Connect("").withKeepAlive(it.keepAlive).withWill(will) }
            r.start()
            assertEquals(CLEAN or WILL, r.transport.open().takeFlags())
            assertTrue(r.transport.dials == 1)
        }

    private companion object {
        const val CLEAN = 0b10
        const val WILL = 0b100
    }
}
