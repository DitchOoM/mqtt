@file:OptIn(MqttEngineApi::class, com.ditchoom.mqtt.MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.UnsubAckReason
import com.ditchoom.mqtt.wire.AckProperties
import com.ditchoom.mqtt.wire.Mqtt5UnsubAck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Who hears what of a drop: several callers at once, a crash right after the answer, and a server that says no to UNSUBSCRIBE. */
abstract class KeptDropTests<C : Any> internal constructor(
    proto: Proto<C>,
) : KeptSessionBench<C>(proto) {
    private fun TestScope.asks(
        of: StoredClient<C>,
        filter: String,
    ): Deferred<DropResult> =
        backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            of.rig.mqtt.kept
                .drop(TopicFilter.of(filter))
        }

    @Test
    fun everyCallerThatDropsOneFilterHearsTheSameAnswer() =
        runTest {
            val s = next(subscribed("old"))
            for (i in 1..2) s.arrives(q1(i), "old", "a")
            val first = asks(s, "old")
            val sameLanePass = asks(s, "old")
            s.rig.step()
            val whileItIsStored = asks(s, "old")
            s.rig.step()
            assertTrue(listOf(first, sameLanePass, whileItIsStored).none { it.isCompleted }, "nothing is stored yet")
            s.answers()
            for (answer in listOf(first, sameLanePass, whileItIsStored)) {
                assertEquals(2, assertIs<DropResult.Dropped>(answer.await()).messages)
            }
            assertEquals(1, s.rig.packets().count { it.startsWith("a2") }, "one UNSUBSCRIBE")
            assertSame(DropResult.NotKept, drops(s, "old"), "dropped before, and the server has not answered yet")
        }

    @Test
    fun everyCallerThatDropsOneFilterHearsThatTheClientEnded() =
        runTest {
            val s = next(subscribed("old"))
            val asked = List(3) { asks(s, "old").also { s.rig.step() } }
            s.rig.mqtt.close()
            s.rig.step()
            s.rig.link.finish()
            s.rig.step()
            for (answer in asked) assertIs<DropResult.ClientEnded>(answer.await())
        }

    /** The process is over the moment [isOver] says so: what the client gives the store from then on reaches no disk. */
    private class Mortal(
        private val engine: MqttStoreEngine,
        private val isOver: () -> Boolean,
    ) : MqttStoreEngine by engine {
        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted = if (isOver()) Noted.Taken else engine.note(session, entry, note, done)

        override fun endOfPass() {
            if (!isOver()) engine.endOfPass()
        }
    }

    /**
     * The reader looked and left, so no subscription is for "a", which is stored, nor for "b", which the store is still writing. "b" is
     * dropped, alone or with "a", and the process ends the moment the caller hears it: no later run finds what was dropped.
     */
    @Test
    fun whatIsDroppedWhileItIsBeingStoredStaysDroppedWhenTheProcessEndsAtTheAnswer() =
        runTest {
            for ((filter, stays) in listOf("t/b" to listOf("a"), "t/+" to emptyList())) {
                val disk = subscribed("t/#")
                var isHeard: () -> Boolean = { false }
                val s = next(disk, around = { Mortal(it) { isHeard() } })
                s.arrives(q1(1), "t/a", "a")
                val leaves = CompletableDeferred<Unit>()
                backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t/#"), QoS.ExactlyOnce) { leaves.await() } }
                s.answers()
                grants(s)
                s.rig.publishIn(q1(2), "t/b", "b")
                leaves.complete(Unit)
                s.rig.step()
                s.rig.feed(proto.unsubAck(s.rig.listId(s.rig.packets().single { it.startsWith("a2") })))
                assertEquals(listOf("a", "b"), s.texts())
                val drop = asks(s, filter)
                isHeard = { drop.isCompleted }
                s.answers()
                assertEquals(2 - stays.size, assertIs<DropResult.Dropped>(drop.await()).messages)
                assertEquals(stays, StoredClient.open(proto, this, disk).texts(), filter)
            }
        }
}

class KeptDrop311Test : KeptDropTests<Unit>(V311)

class KeptDrop5Test : KeptDropTests<DisconnectReason>(V5) {
    private fun unsubAck(
        id: Int,
        reason: UnsubAckReason,
    ): ReadBuffer {
        val out = BufferFactory.managed().allocate(64.bytes)
        Mqtt5UnsubAck(PacketId.of(id), AckProperties.None, listOf(reason)).encodeInto(out)
        out.resetForRead()
        return out
    }

    /** The server refused UNSUBSCRIBE, so it still holds the subscription: the record stays, and the next run asks again. */
    @Test
    fun aDropTheServerRefusedIsAskedForAgainByTheNextRun() =
        runTest {
            for (reason in listOf(ReasonCode.NotAuthorized, ReasonCode.UnspecifiedError, ReasonCode.ImplementationSpecificError)) {
                val disk = subscribed("old")
                val s = next(disk)
                assertIs<DropResult.Dropped>(drops(s, "old"))
                s.rig.feed(unsubAck(s.rig.listId(s.rig.packets().single { it.startsWith("a2") }), reason))
                s.answers()
                assertEquals(1, s.subscriptionsStored(), "$reason")
                s.goes()
                val later = StoredClient.open(proto, this, disk)
                later.rig.live(SessionPresent.Present)
                later.answers()
                assertEquals(
                    emptyList(),
                    later.rig.mqtt.kept
                        .subscriptions(),
                    "dropped for good, as the application was told",
                )
                val again = later.rig.packets().single { it.startsWith("a2") }
                later.rig.feed(unsubAck(later.rig.listId(again), ReasonCode.NoSubscriptionExisted))
                later.answers()
                assertEquals(0, later.subscriptionsStored(), "a yes, also when there was none")
            }
        }

    /** The reader left and the server refused to let go: the next run still knows that the server holds the filter. */
    @Test
    fun aSubscriptionTheServerDidNotLetGoOfStaysStored() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            val reader = reads(s, "t")
            reader.cancel()
            s.answers()
            s.rig.feed(unsubAck(s.rig.listId(s.rig.packets().single { it.startsWith("a2") }), ReasonCode.NotAuthorized))
            s.answers()
            assertEquals(1, s.subscriptionsStored())
        }
}
