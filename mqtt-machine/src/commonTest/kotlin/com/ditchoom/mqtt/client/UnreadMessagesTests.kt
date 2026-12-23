@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.Keeping
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun ReadBuffer.text() = hex().chunked(2).joinToString("") { it.toInt(16).toChar().toString() }

/** A client with a store and messages nobody of this process has subscribed to yet. */
abstract class UnreadMessagesTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun TestScope.reader(
        of: StoredClient<C>,
        filter: String = "t",
        into: MutableList<String>,
        qos: QoS = QoS.ExactlyOnce,
    ) = backgroundScope.launch {
        of.rig.mqtt.subscribe(TopicFilter.of(filter), qos) { readEach { into += it.payload.text() } }
    }

    private fun StoredClient<C>.grants() {
        answers()
        for (p in rig.packets()) if (p.startsWith("8")) rig.feed(proto.subAck(rig.listId(p), QoS.ExactlyOnce))
        answers()
    }

    private fun window(messages: Int) = MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(messages))

    /** An earlier process that subscribed to t, whose store then got [texts] with nobody there to handle them. */
    private suspend fun TestScope.left(
        vararg texts: String,
        delivery: (Int) -> Delivery = ::q1,
        settings: MqttSettings = MqttSettings.Default,
    ): InMemoryRecords {
        val disk = InMemoryRecords()
        val first = StoredClient.open(proto, this, disk, settings = settings)
        first.rig.live()
        val reader = reader(first, into = ArrayList())
        first.grants()
        val second = StoredClient.open(proto, this, disk, settings = settings)
        second.rig.live(SessionPresent.Present)
        texts.forEachIndexed { i, text ->
            second.rig.publishIn(delivery(i + 1), "t", text)
            second.answers()
        }
        reader.cancel()
        return disk
    }

    @Test
    fun theyWaitForTheirSubscriptionAndComeInOrderBeforeNewOnes() =
        runTest {
            val disk = left("a", "b", "c")
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Present)
            s.rig.publishIn(q1(4), "t", "d")
            s.answers()
            assertEquals(0L, s.rig.mqtt.unmatched, "not one is acknowledged as nobody's")
            val got = ArrayList<String>()
            reader(s, into = got)
            s.answers()
            assertEquals(emptyList(), got, "the broker has not granted it")
            val subscribe = s.rig.packets().single { it.startsWith("8") }
            s.rig.publishIn(q1(5), "t", "e")
            s.rig.feed(proto.subAck(s.rig.listId(subscribe), QoS.ExactlyOnce))
            s.rig.publishIn(q1(6), "t", "f")
            s.answers()
            assertEquals(listOf("a", "b", "c", "d", "e", "f"), got)
            assertEquals(emptyList(), s.engine.packets())
        }

    /** What nobody reads is acknowledged from the store, so it is in nobody's way. */
    @Test
    fun otherTopicsGoOn() =
        runTest {
            val disk = left("a", settings = window(4))
            val s = StoredClient.open(proto, this, disk, settings = window(4))
            s.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reader(s, "other", got)
            s.grants()
            for (i in 1..40) {
                s.rig.publishIn(q1(i), if (i % 2 == 0) "other" else "t", "$i")
                s.answers()
                assertEquals(listOf(s.rig.ack(PacketType.PubAck, i)), s.rig.packets())
            }
            assertEquals((2..40 step 2).map { "$it" }, got)
            assertEquals(21, s.engine.packets().size)
        }

    @Test
    fun aRefusedSubscriptionLeavesThemInTheStore() =
        runTest {
            val disk = left("a", "b")
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reader(s, into = got)
            s.answers()
            s.rig.feed(proto.subAckRaw(s.rig.listId(s.rig.packets().single()), 0x80))
            s.answers()
            assertEquals(emptyList(), got)
            assertEquals(listOf("a", "b"), s.texts())
        }

    @Test
    fun aSubscriptionThatIsLeftBeforeItReceivesLeavesThemInTheStore() =
        runTest {
            val disk = left("a", "b")
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Present)
            val ran = backgroundScope.launchAnswer { s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { "looked" } }
            s.grants()
            assertIs<SubscribeResult.Acked<String>>(ran())
            assertEquals(listOf("a", "b"), s.texts())
            val got = ArrayList<String>()
            s.rig.packets().ifEmpty { listOf() }
            reader(s, "t/#", got)
            s.grants()
            assertEquals(listOf("a", "b"), got, "any subscription that matches gets them")
        }

    /** More wait than one hand-off holds: the rest follows as there is room, and nothing is dropped. */
    @Test
    fun moreThanTheWindowComeOneAfterTheOther() =
        runTest {
            val texts = Array(9) { "$it" }
            val disk = left(*texts, settings = window(2))
            val s = StoredClient.open(proto, this, disk, settings = window(2))
            s.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reader(s, into = got)
            s.grants()
            assertEquals(texts.toList(), got)
            assertEquals(emptyList(), s.engine.packets())
        }

    /** The catch-all is for topics nobody subscribed to; a topic an earlier run subscribed to has its reader on the way. */
    @Test
    fun theCatchAllGetsOnlyWhatNoSubscriptionIsExpectedFor() =
        runTest {
            val disk = left("a")
            val got = ArrayList<String>()
            val settings = MqttSettings.Default.withUnmatched(Unmatched.To { got += it.payload.text() })
            val s = StoredClient.open(proto, this, disk, settings = settings)
            s.rig.live(SessionPresent.Present)
            s.rig.publishIn(q1(9), "elsewhere", "x")
            s.answers()
            assertEquals(listOf("x"), got)
            assertEquals(listOf("a"), s.texts())
        }

    /** The application is gone while its block still ran: the broker goes on queueing, and what was not handled stays. */
    @Test
    fun closeKeepsWhatWaitsBehindABusyHandler() =
        runTest {
            val disk = left("a", "b", "c")
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Present)
            val began = CompletableDeferred<Unit>()
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) {
                    readEach {
                        began.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            s.grants()
            began.await()
            s.rig.packets()
            s.rig.mqtt.close()
            s.answers()
            s.rig.transport.advance(MqttSettings.Default.closeWithin.inWholeNanoseconds / 2)
            s.answers()
            assertEquals(listOf("e000"), s.rig.packets(), "DISCONNECT and no UNSUBSCRIBE")
            assertEquals(listOf("a", "b", "c"), s.texts())
            val next = StoredClient.open(proto, this, disk)
            next.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reader(next, into = got)
            next.grants()
            assertEquals(listOf("a", "b", "c"), got)
        }

    /** The handler of t is stuck; other keeps getting its messages, whatever comes for t. */
    @Test
    fun aStuckHandlerDoesNotStopOtherTopics() =
        runTest {
            val s = StoredClient.open(proto, this, settings = window(8))
            s.rig.live()
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { awaitCancellation() } }
            }
            val got = ArrayList<String>()
            reader(s, "other", got)
            s.grants()
            for (i in 1..60) {
                s.rig.publishIn(q1(i), if (i % 2 == 0) "other" else "t", "$i")
                s.answers()
            }
            assertEquals((2..60 step 2).map { "$it" }, got)
        }

    /** Handed over by an earlier link, not begun: it is the client's own, and the broker never sends it again. */
    @Test
    fun aStoredMessageQueuedBehindAHandlerOutlivesTheLink() =
        runTest {
            for (delivery in listOf<(Int) -> Delivery>(::q1, ::q2)) {
                val disk = left("a", "b", delivery = delivery)
                val s = StoredClient.open(proto, this, disk)
                s.rig.live(SessionPresent.Present)
                val busy = CompletableDeferred<Unit>()
                val got = ArrayList<String>()
                backgroundScope.launch {
                    s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) {
                        readEach {
                            got += it.payload.text()
                            busy.await()
                        }
                    }
                }
                s.grants()
                s.rig.link.lose()
                s.answers()
                busy.complete(Unit)
                s.answers()
                assertEquals(listOf("a", "b"), got)
            }
        }

    /** Stored away from behind a busy handler and acknowledged: the broker does not send it again, so its first copy is handled. */
    @Test
    fun aQueuedMessageThatWasStoredAwayIsHandledAfterItsLink() =
        runTest {
            val s = StoredClient.open(proto, this, settings = window(4))
            s.rig.live()
            val busy = CompletableDeferred<Unit>()
            val got = ArrayList<String>()
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) {
                    readEach {
                        got += it.payload.text()
                        busy.await()
                    }
                }
            }
            s.grants()
            listOf("a", "b", "c", "d", "e").forEachIndexed { i, text ->
                s.rig.publishIn(q1(i + 1), "t", text)
                s.answers()
            }
            assertEquals(listOf(s.rig.ack(PacketType.PubAck, 1), s.rig.ack(PacketType.PubAck, 2)), s.rig.packets())
            s.rig.link.lose()
            s.answers()
            busy.complete(Unit)
            s.answers()
            s.rig.clock.advance(60_000_000_000)
            s.rig.reconnect(SessionPresent.Present)
            listOf("c", "d", "e").forEachIndexed { i, text -> s.rig.publishIn(q1(i + 3).redelivered(), "t", text) }
            s.answers()
            assertEquals(listOf("a", "b", "c", "d", "e"), got)
            assertEquals(emptyList(), s.engine.packets())
        }

    /** Unread, being read, stored away and not sent: whatever a client with a store holds, it gives back when it is over. */
    @Test
    fun aClientThatIsOverHoldsNoMemory() =
        runTest {
            val disk = left("a", "b", settings = window(4))
            repeat(2) { round ->
                val memory = LiveBuffers()
                val s = StoredClient.open(proto, this, disk, settings = window(4), clientMemory = memory)
                s.rig.start()
                s.publish("offline")
                s.answers()
                s.rig.reconnect(SessionPresent.Present)
                val busy = CompletableDeferred<Unit>()
                val reader =
                    backgroundScope.launch {
                        s.rig.mqtt.subscribe(
                            TopicFilter.of("other"),
                            QoS.ExactlyOnce,
                        ) { readEach { busy.await() } }
                    }
                s.grants()
                for (i in 1..9) {
                    s.rig.publishIn(q1(i + 10 * round), if (i % 3 == 0) "t" else "other", "$i")
                    s.answers()
                }
                s.rig.mqtt.close()
                s.answers()
                s.rig.link.finish()
                s.answers()
                busy.complete(Unit)
                reader.join()
                s.answers()
                memory.assertNoneLive()
            }
        }

    /**
     * A backlog is handed to a reader that has room for a few messages at a time with a look at each message once, not at every message
     * that remains for each delivery: [Received.visited] counts the messages looked at. Quadratic on 600 messages is over a hundred thousand.
     */
    @Test
    fun aBacklogIsHandedOverWithOneLookAtEachMessage() =
        runTest {
            val count = 600
            val disk = left(*Array(count) { "m$it" }, settings = window(4))
            val s = StoredClient.open(proto, this, disk, settings = window(4))
            s.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reader(s, into = got)
            s.grants()
            s.answers()
            assertEquals(List(count) { "m$it" }, got)
            val visited = (s.rig.mqtt.core.machines.keeping as Keeping.InStore).ledger.received.visited
            assertTrue(visited <= 8L * count, "$visited looks for $count messages")
        }
}

class UnreadMessages311Test : UnreadMessagesTests<Unit>(V311)

class UnreadMessages5Test : UnreadMessagesTests<DisconnectReason>(V5)
