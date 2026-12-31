@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Settlement
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** An app that leaves for good: [Mqtt.endSession], with a store, on both versions. */
abstract class EndSessionTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** What the broker reads of the last word: 5.0 says Session Expiry Interval 0, 3.1.1 can only say DISCONNECT. */
    private fun says(packets: List<String>): Boolean =
        if (proto === V5) packets.any { it.startsWith("e0") && it.endsWith("1100000000") } else packets.contains("e000")

    /** 3.1.1 has no word for ending a session: a second connection, clean, with the same client id, says DISCONNECT. */
    private fun finishesWithACleanConnection(rig: ClientRig<C>) {
        val second = rig.transport.open()
        val connect = second.writtenHex()
        assertTrue(connect.startsWith("10"), "CONNECT: $connect")
        assertTrue(connect.substring(18, 20).toInt(16) and 0b10 != 0, "Clean Session = 1: $connect")
        second.feed(proto.connAck(com.ditchoom.mqtt.SessionPresent.Absent, 0xFFFF))
        rig.step()
        assertEquals("e000", second.writtenHex().replace(Regex("\\|[A-Za-z]+\\|"), ""))
        second.finish()
        rig.step()
    }

    @Test
    fun theStoreForgetsEverythingBeforeTheBrokerIsToldAndTheSessionIsForgotten() =
        runTest {
            val s = StoredClient.open(proto, this, settings = MqttSettings.Default)
            s.rig.live()
            backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.AtLeastOnce) { awaitCancellation() } }
            s.answers()
            val subscribe = s.rig.packets().single { it.startsWith("82") }
            s.rig.feed(proto.subAck(s.rig.listId(subscribe), QoS.AtLeastOnce))
            val handle = s.publish("a", Confirmed.AtLeastOnce)
            s.answers()
            assertTrue(s.rig.packets().any { it.startsWith("32") }, "the publish left")
            assertTrue(s.engine.stored().isNotEmpty(), "the session is stored before it ends")
            val ended = backgroundScope.async { s.rig.mqtt.endSession() }
            s.rig.step()
            s.answers()
            // The store is empty by the time the broker is told: nothing is stored, and the last word is out.
            assertEquals(emptyList(), s.engine.stored())
            assertTrue(says(s.rig.packets()), "the last word on the running link")
            s.rig.link.finish()
            s.rig.step()
            if (proto === V311) finishesWithACleanConnection(s.rig)
            val end = ended.await()
            val result = assertIs<SessionEnd.Ended>(end)
            assertEquals(ForgetOutcome.Forgotten, result.broker)
            assertEquals(1, result.left.unfinishedPublishes)
            assertEquals(1, result.left.subscriptions)
            val failed = assertIs<PublishState.Ended.Failed>(handle.state.value)
            assertIs<PublishResult.SentNoAck>(failed.result)
            assertEquals(SessionEnded, (failed.result as PublishResult.SentNoAck).why)
        }

    @Test
    fun withoutALinkTheStoreIsEmptiedAndTheBrokerMayStillHoldTheSession() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.start()
            val ended = backgroundScope.async { s.rig.mqtt.endSession() }
            s.rig.step()
            s.answers()
            val end = assertIs<SessionEnd.Ended>(ended.await())
            assertEquals(emptyList(), s.engine.stored())
            // No link was ever up: this run never asked the broker to hold anything.
            assertEquals(ForgetOutcome.Forgotten, end.broker)
        }

    @Test
    fun aSecondCallAnswersWhatTheFirstDidAndCloseAfterItChangesNothing() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            val first = backgroundScope.async { s.rig.mqtt.endSession() }
            val second = backgroundScope.async { s.rig.mqtt.endSession() }
            s.rig.step()
            s.answers()
            s.rig.mqtt.close()
            s.rig.step()
            s.rig.link.finish()
            s.rig.step()
            if (proto === V311) finishesWithACleanConnection(s.rig)
            val a = first.await()
            val b = second.await()
            assertTrue(a === b, "the same answer")
            assertIs<SessionEnd.Ended>(a)
        }

    @Test
    fun endSessionAfterCloseChangesNothing() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            s.rig.mqtt.close()
            s.rig.step()
            assertEquals(SessionEnd.AlreadyClosed, s.rig.mqtt.endSession())
        }

    @Test
    fun aPublishAfterEndSessionBeganIsNotSent() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            val ended = backgroundScope.async { s.rig.mqtt.endSession() }
            s.rig.step()
            val late = s.publish("b", Confirmed.AtLeastOnce)
            val failed = assertIs<PublishState.Ended.Failed>(late.state.value)
            assertEquals(SessionEnded, (failed.result as PublishResult.Failed).why)
            s.answers()
            s.rig.link.finish()
            s.rig.step()
            if (proto === V311) finishesWithACleanConnection(s.rig)
            ended.await()
        }

    /** Says at the end of a pass that the storage failed, or refuses at once: either way it forgets nothing. */
    private class CannotForget(
        private val engine: MqttStoreEngine,
        private val takes: Boolean,
        private val abandons: (Place) -> Unit,
    ) : MqttStoreEngine by engine {
        private val why = StoreFailure.Damaged("the test")
        private val taken = ArrayList<Place>()
        override var state: StoreState = StoreState.Working
            private set

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted = if (state is StoreState.Stopped) Noted.Stopped(why) else engine.note(session, entry, note, done)

        override fun forget(
            session: SessionKey,
            done: Place,
        ): Noted {
            if (takes) return Noted.Taken.also { taken += done }
            state = StoreState.Stopped(why)
            return Noted.Stopped(why)
        }

        override fun endOfPass() {
            engine.endOfPass()
            if (taken.isEmpty()) return
            state = StoreState.Stopped(why)
            taken.forEach(abandons)
            taken.clear()
        }
    }

    /** The store still has the messages, and the next run sends them: nobody hears that they ended with their session. */
    @Test
    fun aPublishDoesNotEndWithASessionTheStoreCouldNotForget() =
        runTest {
            for (takes in listOf(false, true)) {
                for (hasLeft in listOf(false, true)) {
                    val at = "takes=$takes, hasLeft=$hasLeft"
                    val disk = InMemoryRecords()
                    lateinit var s: StoredClient<C>
                    s =
                        StoredClient.open(
                            proto,
                            this,
                            disk,
                            around = { CannotForget(it, takes) { place -> s.settle(place, Settlement.Abandoned) } },
                        )
                    if (hasLeft) s.rig.live() else s.rig.start()
                    val handle = s.publish("a", Confirmed.AtLeastOnce)
                    s.answers()
                    val ended = backgroundScope.async { s.rig.mqtt.endSession() }
                    s.answers()
                    assertIs<SessionEnd.StoreStopped>(ended.await(), at)
                    if (hasLeft) s.rig.link.finish()
                    s.answers()
                    val result = assertIs<PublishState.Ended.Failed>(handle.state.value, at).result
                    if (hasLeft) {
                        assertNotEquals(SessionEnded, assertIs<PublishResult.SentNoAck>(result, at).why, "$at: the session is not over")
                    } else {
                        assertIs<PublishResult.QueuedInStore>(result, at)
                    }
                    val next = StoredClient.open(proto, this, disk)
                    next.rig.live(if (hasLeft) SessionPresent.Present else SessionPresent.Absent)
                    next.answers()
                    assertEquals(listOf("a"), next.rig.packets().map { StoredClient.letter(it) }, "$at: the next run sends it")
                }
            }
        }

    /** No later run asks what was handled: an end for good does not wait for a handler, as [Mqtt.close] does. A drop asked meanwhile is answered. */
    @Test
    fun anEndForGoodDoesNotWaitForAHandler() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { awaitCancellation() } }
            }
            s.answers()
            s.rig.feed(proto.subAck(s.rig.listId(s.rig.packets().single { it.startsWith("82") }), QoS.ExactlyOnce))
            s.answers()
            s.rig.publishIn(ClientRig.q2(1), "t", "a")
            s.answers()
            s.rig.packets()
            val ended = backgroundScope.async { s.rig.mqtt.endSession() }
            s.rig.step()
            val drop =
                backgroundScope.async {
                    s.rig.mqtt.kept
                        .drop(TopicFilter.of("other"))
                }
            s.answers()
            assertTrue(says(s.rig.packets()), "the last word, with the handler still at work")
            s.rig.link.finish()
            s.rig.step()
            if (proto === V311) finishesWithACleanConnection(s.rig)
            assertIs<SessionEnd.Ended>(ended.await())
            assertEquals(SessionEnded, assertIs<DropResult.ClientEnded>(drop.await()).why)
            assertEquals(emptyList(), s.engine.stored())
        }

    /** close() was asked, and endSession() comes from another thread before close() has said so: the session ends for good, and is not closed as away. */
    @Test
    fun anEndThatOvertakesACloseIsTheOneThatCounts() =
        runTest {
            lateinit var clock: Interrupting
            val s = StoredClient.open(proto, this, reads = { Interrupting(it).also { c -> clock = c } })
            s.rig.live()
            s.answers()
            lateinit var ended: Deferred<SessionEnd>
            clock.between = { ended = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { s.rig.mqtt.endSession() } }
            s.rig.mqtt.close()
            s.rig.step()
            assertEquals(emptyList(), s.rig.packets(), "the store has not forgotten it yet")
            s.answers()
            assertTrue(says(s.rig.packets()), "the last word of an end")
            s.rig.link.finish()
            s.rig.step()
            if (proto === V311) finishesWithACleanConnection(s.rig)
            assertEquals(ForgetOutcome.Forgotten, assertIs<SessionEnd.Ended>(ended.await()).broker)
            assertEquals(emptyList(), s.engine.stored())
        }
}

/** The clock of a client, which calls [between] once the next time it is read. */
private class Interrupting(
    private val to: Clock,
) : Clock by to {
    var between: () -> Unit = {}

    override fun now(): Nanos {
        between.also { between = {} }()
        return to.now()
    }
}

class EndSession311Test : EndSessionTests<Unit>(V311)

class EndSession5Test : EndSessionTests<DisconnectReason>(V5)
