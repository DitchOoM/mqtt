@file:OptIn(MqttEngineApi::class, InternalSocketApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A client with a store is closed while its handlers are at work. A message whose handler began is handled in this run and in no later
 * one; one that still waited for its handler is left to the next run. Virtual time; the test ends each handler when it likes.
 */
abstract class HandlersAtCloseTests<C : Any> internal constructor(
    private val proto: Proto<C>,
    private val normal: C,
) {
    /** One run of the program: what its handlers began and may finish. */
    private inner class Run(
        val s: StoredClient<C>,
    ) {
        val began = ArrayList<String>()
        val mayFinish = HashMap<String, CompletableDeferred<Unit>>()
        val disconnect = proto.disconnect(normal).hex()

        fun finish(text: String) {
            mayFinish.getValue(text).complete(Unit)
            s.answers()
        }

        fun arrives(
            delivery: Delivery,
            text: String,
            topic: String = "t",
        ) {
            s.rig.publishIn(delivery, topic, text)
            s.answers()
        }

        fun close() {
            s.rig.mqtt.close()
            s.answers()
        }

        fun ends() {
            s.rig.link.finish()
            s.answers()
        }

        /** The clock moves, and the link is woken if it asked to be. */
        fun later(millis: Long) {
            s.rig.transport.advance(millis * 1_000_000)
            s.answers()
        }
    }

    private fun waits(run: Run): suspend (String) -> Unit =
        {
            run.began += it
            run.mayFinish.getOrPut(it) { CompletableDeferred() }.await()
        }

    private fun TestScope.asks(
        run: Run,
        filter: String = "t",
        each: suspend (String) -> Unit = waits(run),
    ) {
        backgroundScope.launch {
            run.s.rig.mqtt
                .subscribe(TopicFilter.of(filter), QoS.ExactlyOnce) { readEach { each(StoredClient.letter(it.payload.hex())) } }
        }
        run.s.answers()
    }

    private fun TestScope.reads(
        run: Run,
        filter: String = "t",
        each: suspend (String) -> Unit = waits(run),
    ) {
        asks(run, filter, each)
        for (p in run.s.rig.packets()) if (p.startsWith("8")) run.s.rig.feed(proto.subAck(run.s.rig.listId(p), QoS.ExactlyOnce))
        run.s.answers()
    }

    private suspend fun TestScope.run(
        disk: InMemoryRecords,
        present: SessionPresent = SessionPresent.Absent,
    ): Run {
        val s = StoredClient.open(proto, this, disk)
        s.rig.live(present)
        s.answers()
        return Run(s)
    }

    /** The next run gets what the server still has, and handles at once. Answers what it handled. */
    private suspend fun TestScope.handledNext(
        disk: InMemoryRecords,
        vararg again: Pair<Delivery, String>,
    ): List<String> {
        val next = run(disk, SessionPresent.Present)
        val handled = ArrayList<String>()
        reads(next) { handled += it }
        for ((delivery, text) in again) next.arrives(delivery.redelivered(), text)
        return handled
    }

    @Test
    fun disconnectWaitsForTheHandlerThatBeganAndNoOtherBegins() =
        runTest {
            for (q in listOf<(Int) -> Delivery>(::q1, ::q2)) {
                val disk = InMemoryRecords()
                val run = run(disk)
                reads(run)
                run.arrives(q(1), "a")
                run.arrives(q(2), "b")
                assertEquals(emptyList(), run.s.rig.packets())
                run.close()
                assertEquals(emptyList(), run.s.rig.packets(), "a is being handled")
                run.arrives(q(3), "c")
                run.finish("a")
                val answer = if (q(1).qos == QoS.ExactlyOnce) PacketType.PubRec else PacketType.PubAck
                assertEquals(listOf(run.s.rig.ack(answer, 1), run.disconnect), run.s.rig.packets())
                run.ends()
                assertEquals(listOf("a"), run.began)
                assertNotNull(run.s.rig.closed)
                val again = listOfNotNull(q(1) to "a", q(2) to "b", q(3) to "c").drop(if (answer == PacketType.PubAck) 1 else 0)
                assertEquals(listOf("b", "c"), handledNext(disk, *again.toTypedArray()))
            }
        }

    /** PUBREC waits for the storage, and so does DISCONNECT. */
    @Test
    fun disconnectWaitsForTheNoteOfWhatWasHandled() =
        runTest {
            val run = run(InMemoryRecords())
            reads(run)
            run.arrives(q2(1), "a")
            run.close()
            run.mayFinish.getValue("a").complete(Unit)
            run.s.rig.step()
            assertEquals(emptyList(), run.s.rig.packets())
            run.s.answers()
            assertEquals(listOf(run.s.rig.ack(PacketType.PubRec, 1), run.disconnect), run.s.rig.packets())
        }

    /** Half of the close's limit is for the handlers; then DISCONNECT leaves, so that the server does not take us for lost. */
    @Test
    fun aHandlerThatDoesNotReturnHoldsUpDisconnectForHalfTheLimitAndTheClientForAllOfIt() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run)
            run.arrives(q2(1), "a")
            val half =
                run.s.rig.mqtt.core.settings.closeWithin.inWholeMilliseconds / 2
            run.close()
            run.later(half - 1)
            assertEquals(emptyList(), run.s.rig.packets())
            run.later(1)
            assertEquals(listOf(run.disconnect), run.s.rig.packets())
            run.ends()
            assertNull(run.s.rig.closed, "the handler has the rest of the limit")
            run.later(half - 1)
            assertNull(run.s.rig.closed)
            run.later(1)
            assertNotNull(run.s.rig.closed)
            assertEquals(listOf("a"), handledNext(disk, q2(1) to "a"), "nobody knows whether it was handled")
        }

    @Test
    fun aHandlerThatReturnsAfterDisconnectIsNotedAllTheSame() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run)
            run.arrives(q2(1), "a")
            run.close()
            run.later(
                run.s.rig.mqtt.core.settings.closeWithin.inWholeMilliseconds / 2,
            )
            run.ends()
            run.finish("a")
            assertNotNull(run.s.rig.closed)
            assertEquals(emptyList(), handledNext(disk, q2(1) to "a"))
        }

    @Test
    fun aLinkLostWhileDisconnectWaitsChangesNothingForTheHandler() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run)
            run.arrives(q2(1), "a")
            run.arrives(q2(2), "b")
            run.close()
            run.s.rig.link
                .lose()
            run.s.answers()
            assertNull(run.s.rig.closed, "a is being handled")
            run.finish("a")
            assertNotNull(run.s.rig.closed)
            assertEquals(listOf("a"), run.began)
            assertEquals(listOf("b"), handledNext(disk, q2(1) to "a", q2(2) to "b"))
        }

    @Test
    fun aHandlerMayCloseItsOwnClient() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run) {
                run.began += it
                run.s.rig.mqtt
                    .close()
            }
            run.s.rig.link
                .feed(proto.publish(q2(1), "t", "a"))
            run.s.rig.link
                .feed(proto.publish(q2(2), "t", "b"))
            run.s.answers()
            assertEquals(listOf(run.s.rig.ack(PacketType.PubRec, 1), run.disconnect), run.s.rig.packets())
            run.ends()
            assertEquals(listOf("a"), run.began)
            assertEquals(listOf("b"), handledNext(disk, q2(1) to "a", q2(2) to "b"))
        }

    /** A message of the store, handed over to a handler that outlives the link: there is no DISCONNECT to wait, and the handler is waited for. */
    @Test
    fun aStoredMessageThatIsBeingHandledIsWaitedForWithoutALink() =
        runTest {
            val disk = InMemoryRecords()
            val first = run(disk)
            reads(first)
            first.close()
            first.ends()
            // Nobody reads yet, so both are stored.
            val second = run(disk, SessionPresent.Present)
            for ((at, text) in listOf("a", "b").withIndex()) second.arrives(q1(at + 1), text)
            assertEquals(listOf("a", "b"), second.s.texts())
            reads(second)
            assertEquals(listOf("a"), second.began)
            second.s.rig.link
                .lose()
            second.s.answers()
            second.close()
            assertNull(second.s.rig.closed)
            second.finish("a")
            assertNotNull(second.s.rig.closed)
            assertEquals(listOf("b"), second.s.texts())
            assertEquals(listOf("b"), handledNext(disk))
        }

    /** Two subscriptions, one message: its second handler gets it though the client closes, or the first would have to see it again. */
    @Test
    fun aMessageThatOneHandlerBeganReachesTheOthersItIsFor() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run, "t")
            val second = ArrayList<String>()
            val firstMayFinish = CompletableDeferred<Unit>()
            reads(run, "+") {
                second += it
                firstMayFinish.await()
            }
            run.arrives(q2(1), "a")
            run.arrives(q2(2), "b")
            run.close()
            firstMayFinish.complete(Unit)
            run.s.answers()
            assertEquals(emptyList(), run.s.rig.packets(), "the other handler of a is at work")
            run.finish("a")
            assertEquals(listOf(run.s.rig.ack(PacketType.PubRec, 1), run.disconnect), run.s.rig.packets())
            assertEquals(listOf("a") to listOf("a"), run.began to second)
        }

    /** A message handled behind one that is not cannot be acknowledged (the order), and is not repeated either. */
    @Test
    fun whatIsHandledBehindAMessageLeftToTheNextRunIsNoted() =
        runTest {
            val disk = InMemoryRecords()
            val run = run(disk)
            reads(run, "t")
            reads(run, "u")
            run.arrives(q2(1), "a")
            run.arrives(q2(2), "b")
            run.arrives(q2(3), "c", topic = "u")
            assertEquals(listOf("a", "c"), run.began)
            run.close()
            run.finish("c")
            run.finish("a")
            assertEquals(listOf(run.s.rig.ack(PacketType.PubRec, 1), run.disconnect), run.s.rig.packets())
            run.ends()
            assertEquals(
                2,
                run.s.engine
                    .stored { it == EntryKind.HandledIdentifier }
                    .size,
                "a and c",
            )
        }

    /** A close that is asked again with less time counts. */
    @Test
    fun anImmediateEndDoesNotWaitForAHandler() =
        runTest {
            val run = run(InMemoryRecords())
            reads(run)
            run.arrives(q2(1), "a")
            run.close()
            assertNull(run.s.rig.closed)
            backgroundScope.launch {
                run.s.rig.owned
                    .endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
            }
            run.s.answers()
            assertNotNull(run.s.rig.closed)
        }
}

class HandlersAtClose311Test : HandlersAtCloseTests<Unit>(V311, Unit)

class HandlersAtClose5Test : HandlersAtCloseTests<DisconnectReason>(V5, ReasonCode.NormalDisconnection)
