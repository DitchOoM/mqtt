@file:OptIn(MqttEngineApi::class, com.ditchoom.mqtt.MqttCodecInternals::class)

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
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.SubscriptionIdentifiers
import com.ditchoom.mqtt.wire.PublishProperties
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a client says of the session its store keeps, and what dropping a subscription does. The storage answers when the test says so.
 * Virtual time.
 */
abstract class KeptSessionTests<C : Any> internal constructor(
    internal val proto: Proto<C>,
) {
    internal fun window(messages: Int) = MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(messages))

    internal fun TestScope.reads(
        of: StoredClient<C>,
        filter: String,
        into: MutableList<String> = ArrayList(),
    ) = backgroundScope
        .launch {
            of.rig.mqtt.subscribe(TopicFilter.of(filter), QoS.ExactlyOnce) { readEach { into += StoredClient.letter(it.payload.hex()) } }
        }.also {
            of.answers()
            grants(of)
        }

    internal fun grants(of: StoredClient<C>) {
        for (p in of.rig.packets()) if (p.startsWith("8")) of.rig.feed(proto.subAck(of.rig.listId(p), QoS.ExactlyOnce))
        of.answers()
    }

    internal fun StoredClient<C>.arrives(
        delivery: Delivery,
        topic: String,
        text: String,
    ) {
        rig.publishIn(delivery, topic, text)
        answers()
    }

    internal fun StoredClient<C>.goes() {
        rig.mqtt.close()
        answers()
        rig.link.finish()
        answers()
    }

    /** A run that subscribed to [filters], and is gone. */
    internal suspend fun TestScope.subscribed(vararg filters: String): InMemoryRecords {
        val disk = InMemoryRecords()
        val first = StoredClient.open(proto, this, disk)
        first.rig.live()
        for (filter in filters) reads(first, filter)
        first.goes()
        return disk
    }

    /** The next run, connected to a server that kept the session. */
    internal suspend fun TestScope.next(
        disk: InMemoryRecords,
        bounds: StoreBounds = StoreBounds.Unbounded,
        settings: MqttSettings = MqttSettings.Default,
        around: (MqttStoreEngine) -> MqttStoreEngine = { it },
        wall: () -> Long = { 0 },
        warnAt: WarnAt = WarnAt.ThreeQuarters,
    ): StoredClient<C> {
        val s = StoredClient.open(proto, this, disk, bounds = bounds, settings = settings, around = around, wall = wall, warnAt = warnAt)
        s.rig.live(SessionPresent.Present)
        s.answers()
        s.rig.packets()
        return s
    }

    internal fun StoredClient<C>.kept(filter: String) =
        rig.mqtt.kept
            .subscriptions()
            .singleOrNull { it.filter.toString() == filter }

    internal fun UnreadMessages.count(): Int = if (this is UnreadMessages.Of) messages else 0

    /** Asks for the drop, lets the store answer, and gives the result. */
    internal fun TestScope.drops(
        of: StoredClient<C>,
        filter: String,
    ): DropResult {
        val answer =
            backgroundScope.launchAnswer {
                of.rig.mqtt.kept
                    .drop(TopicFilter.of(filter))
            }
        of.answers()
        return answer()
    }

    internal suspend fun StoredClient<C>.subscriptionsStored(): Int = engine.stored { it == EntryKind.Subscription }.size

    // ── looking ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun eachKeptSubscriptionSaysWhoReadsItAndWhatWaitsForIt() =
        runTest {
            val disk = subscribed("old", "read")
            var now = 1_000L
            val s = next(disk, wall = { now })
            reads(s, "read")
            assertSame(UnreadMessages.None, s.kept("old")!!.unread)
            s.arrives(q1(1), "old", "a")
            now = 4_000
            s.arrives(q1(2), "old", "b")
            s.arrives(q1(3), "read", "c")
            now = 6_000
            assertEquals(
                setOf("old", "read"),
                s.rig.mqtt.kept
                    .subscriptions()
                    .map { "${it.filter}" }
                    .toSet(),
            )
            assertEquals(ReadBy.Nobody to ReadBy.ThisRun, s.kept("old")!!.readBy to s.kept("read")!!.readBy)
            val unread = assertIs<UnreadMessages.Of>(s.kept("old")!!.unread)
            val size = proto.publish(q1(1), "old", "a").remaining().toLong()
            assertEquals(Triple(2, 2 * size, 5_000.milliseconds), Triple(unread.messages, unread.bytes, unread.oldest))
            assertSame(UnreadMessages.None, s.kept("read")!!.unread, "handled")
            assertEquals(
                2,
                s.rig.mqtt.kept.unread
                    .count(),
            )
            val fill = assertIs<StoreFill.Of>(s.rig.mqtt.kept.fill)
            assertEquals(4L, fill.entries, "two subscriptions and two messages")

            s.goes()
            val third = StoredClient.open(proto, this, disk, wall = { now })
            assertEquals(2, third.kept("old")!!.unread.count(), "known before the first link, also by a later run")
            third.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            reads(third, "old", got)
            assertEquals(listOf("a", "b"), got)
            assertSame(UnreadMessages.None, third.kept("old")!!.unread)
            assertSame(UnreadMessages.None, third.rig.mqtt.kept.unread)
        }

    /** A handler that is behind: what is stored for it counts until it is handled, and it is named as the one that reads. */
    @Test
    fun whatIsStoredForASlowHandlerCountsUntilItIsHandled() =
        runTest {
            val s = StoredClient.open(proto, this, settings = window(4))
            s.rig.live()
            val goesOn = CompletableDeferred<Unit>()
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { goesOn.await() } }
            }
            s.answers()
            grants(s)
            for (i in 1..12) s.arrives(q1(i), "t", "m")
            val stored = s.engine.packets().size
            assertTrue(stored > 4, "more than a window is stored: $stored")
            assertEquals(stored to ReadBy.ThisRun, s.kept("t")!!.let { it.unread.count() to it.readBy })
            goesOn.complete(Unit)
            s.answers()
            assertSame(UnreadMessages.None, s.kept("t")!!.unread)
            assertEquals(emptyList(), s.engine.packets())
        }

    @Test
    fun aClientWithoutAStoreKeepsNothing() =
        runTest {
            val rig = ClientRig(proto, this)
            rig.live()
            assertEquals(emptyList(), rig.mqtt.kept.subscriptions())
            assertSame(StoreFill.NoStore, rig.mqtt.kept.fill)
            assertSame(UnreadMessages.None, rig.mqtt.kept.unread)
            val answer = backgroundScope.launchAnswer { rig.mqtt.kept.drop(TopicFilter.of("t")) }
            rig.step()
            assertSame(DropResult.NotKept, answer())
        }

    @Test
    fun theCallbackIsCalledWhenSomethingChangedAndAThrowEndsOnlyIt() =
        runTest {
            val s = next(subscribed("old"))
            val kept = s.rig.mqtt.kept
            assertSame(KeptCallback.NotSet, kept.callback)
            val seen = ArrayList<Int>()
            kept.onChange { seen += it.unread.count() }
            assertSame(KeptCallback.Active, kept.callback)
            s.arrives(q1(1), "old", "a")
            assertEquals(1, seen.last())
            val calls = seen.size
            repeat(3) { s.answers() }
            assertEquals(calls, seen.size, "nothing changed")
            kept.onChange { error("the application") }
            s.arrives(q1(2), "old", "b")
            assertIs<IllegalStateException>(assertIs<KeptCallback.Threw>(kept.callback).error)
            s.arrives(q1(3), "old", "c")
            assertEquals(3, kept.unread.count(), "the client goes on")
        }

    // ── dropping ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aDropSendsUnsubscribeRemovesTheRecordAndDeletesWhatWaited() =
        runTest {
            val disk = subscribed("old", "other")
            val s = next(disk)
            for (i in 1..3) s.arrives(q1(i), "old", "a")
            s.arrives(q1(4), "other", "b")
            s.rig.packets()
            val answer =
                backgroundScope.launchAnswer {
                    s.rig.mqtt.kept
                        .drop(TopicFilter.of("old"))
                }
            s.rig.step()
            assertEquals(emptyList(), s.rig.packets(), "the server is told once it is stored")
            s.answers()
            val dropped = assertIs<DropResult.Dropped>(answer())
            assertEquals(3 to 3L * proto.publish(q1(1), "old", "a").remaining(), dropped.messages to dropped.bytes)
            assertEquals(null, s.kept("old"))
            assertEquals(listOf("b"), s.texts())
            val unsubscribe = s.rig.packets().single()
            assertEquals("a2", unsubscribe.take(2))

            // The server had more under way: acknowledged, not kept, counted.
            s.arrives(q1(5), "old", "c")
            assertEquals(listOf(s.rig.ack(PacketType.PubAck, 5)), s.rig.packets())
            assertEquals(1L to listOf("b"), s.rig.mqtt.unmatched to s.texts())

            assertEquals(2, s.subscriptionsStored(), "until the server says yes, a later run has to ask again")
            s.rig.feed(proto.unsubAck(s.rig.listId(unsubscribe)))
            s.answers()
            assertEquals(1, s.subscriptionsStored())
            assertSame(DropResult.NotKept, drops(s, "old"))
        }

    /** The UNSUBSCRIBE is owed, by this run or by whichever has a link next. */
    @Test
    fun aDropWhileOfflineIsFinishedByTheRunThatConnects() =
        runTest {
            val disk = subscribed("old")
            val second = StoredClient.open(proto, this, disk)
            second.rig.start()
            assertIs<DropResult.DroppedOffline>(drops(second, "old"))
            assertEquals(
                emptyList(),
                second.rig.mqtt.kept
                    .subscriptions(),
            )
            // The process dies here.
            val third = StoredClient.open(proto, this, disk)
            assertEquals(
                emptyList(),
                third.rig.mqtt.kept
                    .subscriptions(),
                "dropped for good",
            )
            third.rig.start()
            third.answers()
            third.rig.reconnect(SessionPresent.Present)
            third.answers()
            val unsubscribe = third.rig.packets().single()
            assertEquals("a2", unsubscribe.take(2))
            third.rig.feed(proto.unsubAck(third.rig.listId(unsubscribe)))
            third.answers()
            assertEquals(0, third.subscriptionsStored())
            val fourth = next(disk)
            assertEquals(emptyList(), fourth.rig.packets())
        }

    @Test
    fun aServerThatForgotTheSessionIsNotAskedToUnsubscribe() =
        runTest {
            val disk = subscribed("old")
            val s = StoredClient.open(proto, this, disk)
            s.rig.start()
            assertIs<DropResult.DroppedOffline>(drops(s, "old"))
            s.rig.reconnect(SessionPresent.Absent)
            s.answers()
            assertEquals(emptyList(), s.rig.packets())
            assertEquals(0, s.subscriptionsStored())
        }

    /** The same filter again, right after: the server hears UNSUBSCRIBE, then SUBSCRIBE. */
    @Test
    fun aDroppedFilterCanBeSubscribedAnew() =
        runTest {
            val s = next(subscribed("old"))
            s.arrives(q1(1), "old", "a")
            assertEquals(1, assertIs<DropResult.Dropped>(drops(s, "old")).messages)
            s.rig.packets().single { it.startsWith("a2") }.let { unsubscribe ->
                val got = ArrayList<String>()
                reads(s, "old", got)
                assertEquals(emptyList(), s.rig.packets(), "it waits for the UNSUBACK")
                s.rig.feed(proto.unsubAck(s.rig.listId(unsubscribe)))
                s.answers()
                grants(s)
                s.arrives(q1(2), "old", "b")
                assertEquals(listOf("b"), got)
            }
            assertEquals(1, s.subscriptionsStored())
        }

    @Test
    fun aMessageOfTwoFiltersStaysForTheOther() =
        runTest {
            val disk = subscribed("a/b", "a/+")
            val s = next(disk)
            s.arrives(q1(1), "a/b", "x")
            s.arrives(q1(2), "a/c", "y")
            assertEquals(1 to 2, s.kept("a/b")!!.unread.count() to s.kept("a/+")!!.unread.count())
            assertEquals(
                2,
                s.rig.mqtt.kept.unread
                    .count(),
                "each once",
            )
            assertEquals(0, assertIs<DropResult.Dropped>(drops(s, "a/b")).messages)
            assertEquals(listOf("x", "y"), s.texts())
            assertEquals(2, assertIs<DropResult.Dropped>(drops(s, "a/+")).messages)
            assertEquals(emptyList(), s.texts())
        }

    @Test
    fun aFilterThatIsReadAndOneThatIsNotKeptAreLeftAlone() =
        runTest {
            val s = next(subscribed("t"))
            reads(s, "t")
            assertSame(DropResult.BeingRead, drops(s, "t"))
            assertSame(DropResult.NotKept, drops(s, "elsewhere"))
            assertEquals(emptyList(), s.rig.packets().filter { it.startsWith("a") })
            assertEquals(1, s.subscriptionsStored())
        }

    /** Its reader left before it read them, so no subscription is for them any more: they are seen, and can be deleted. */
    @Test
    fun whatNoSubscriptionIsForAnyMoreIsCountedAndCanBeDeleted() =
        runTest {
            val s = next(subscribed("t"))
            s.arrives(q1(1), "t", "a")
            val ran = backgroundScope.launchAnswer { s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { "looked" } }
            s.answers()
            grants(s)
            val _ = ran()
            s.answers()
            s.rig
                .packets()
                .filter { it.startsWith("a2") }
                .forEach { s.rig.feed(proto.unsubAck(s.rig.listId(it))) }
            s.answers()
            assertEquals(
                emptyList(),
                s.rig.mqtt.kept
                    .subscriptions(),
            )
            assertEquals(
                1,
                s.rig.mqtt.kept.unread
                    .count(),
            )
            assertEquals(1, assertIs<DropResult.Deleted>(drops(s, "t")).messages)
            assertSame(UnreadMessages.None, s.rig.mqtt.kept.unread)
            assertEquals(emptyList(), s.texts())
        }

    /** The server may still name the identifier of a deleted QoS 2 message: its repetition is answered, and the message's bytes are free. */
    @Test
    fun theExchangeOfADeletedQos2MessageIsFinished() =
        runTest {
            for (restarts in listOf(false, true)) {
                val disk = subscribed("old")
                var s = next(disk)
                s.arrives(q2(7), "old", "a")
                assertEquals(listOf(s.rig.ack(PacketType.PubRec, 7)), s.rig.packets())
                assertEquals(1, assertIs<DropResult.Dropped>(drops(s, "old")).messages)
                assertEquals(emptyList(), s.engine.packets())
                if (restarts) {
                    s.goes()
                    s = next(disk)
                    s.arrives(q2(7).redelivered(), "old", "a")
                    assertTrue(s.rig.ack(PacketType.PubRec, 7) in s.rig.packets(), "answered from the record")
                    assertEquals(0L, s.rig.mqtt.unmatched)
                }
                s.rig.packets()
                s.rig.feed(proto.ack(PacketType.PubRel, 7, 0))
                s.answers()
                assertEquals(listOf(s.rig.ack(PacketType.PubComp, 7)), s.rig.packets(), "restarts=$restarts")
                assertEquals(0, s.engine.stored { it == EntryKind.HandledIdentifier }.size)
            }
        }

    /** What is being stored when its filter is dropped is acknowledged and deleted, at either QoS. */
    @Test
    fun aMessageThatIsBeingStoredGoesWithItsFilter() =
        runTest {
            for ((delivery, answer) in listOf(q1(7) to PacketType.PubAck, q2(7) to PacketType.PubRec)) {
                val s = next(subscribed("old"))
                s.rig.publishIn(delivery, "old", "a")
                val drop =
                    backgroundScope.launchAnswer {
                        s.rig.mqtt.kept
                            .drop(TopicFilter.of("old"))
                    }
                s.rig.step()
                s.answers()
                assertEquals(1, assertIs<DropResult.Dropped>(drop()).messages, "$answer")
                assertTrue(s.rig.ack(answer, 7) in s.rig.packets(), "$answer")
                assertEquals(emptyList(), s.engine.packets(), "$answer")
            }
        }

    /** Refuses, for good, the note that a subscription is dropped. */
    private class StopsAtTheDrop(
        private val engine: MqttStoreEngine,
    ) : MqttStoreEngine by engine {
        private val why = StoreFailure.Damaged("the test")
        override var state: StoreState = StoreState.Working
            private set

        override fun note(
            session: com.ditchoom.mqtt.SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted {
            if (note == EntryNote.Dropped) state = StoreState.Stopped(why)
            return if (state is StoreState.Stopped) Noted.Stopped(why) else engine.note(session, entry, note, done)
        }
    }

    @Test
    fun aStoreThatStopsSaysSoAndTheServerIsNotTold() =
        runTest {
            val disk = subscribed("old")
            val s = next(disk, around = ::StopsAtTheDrop)
            s.arrives(q1(1), "old", "a")
            s.rig.packets()
            assertIs<StoreFailure.Damaged>(assertIs<DropResult.StoreStopped>(drops(s, "old")).why)
            assertIs<DropResult.StoreStopped>(drops(s, "old"), "and again")
            assertEquals(emptyList(), s.rig.packets())
            val next = next(disk)
            assertEquals(1, next.kept("old")!!.unread.count(), "the next run has it")
        }

    @Test
    fun aClientThatEndsAnswersTheDropItWasAskedFor() =
        runTest {
            val s = next(subscribed("old"))
            val drop =
                backgroundScope.launchAnswer {
                    s.rig.mqtt.kept
                        .drop(TopicFilter.of("old"))
                }
            s.rig.step()
            s.rig.mqtt.close()
            s.rig.step()
            s.rig.link.finish()
            s.rig.step()
            assertIs<DropResult.ClientEnded>(drop())
            assertIs<DropResult.ClientEnded>(drops(s, "old"), "one that is over")
        }

    // ── a store that fills up ───────────────────────────────────────────────────────────────────────────────────────

    /** The owner's case: a filter nobody reads fills the store, and every topic stops. It is seen coming, and the drop lets the others go on. */
    @Test
    fun aDropLetsTheOtherTopicsGoOnAfterAFullStore() =
        runTest {
            val size = proto.publish(q1(1), "old", "x".repeat(30)).remaining().toLong()
            // The subscriptions take some of it too.
            val bounds = StoreBounds(Long.MAX_VALUE, 5 * size)
            val s = next(subscribed("old"), bounds, window(4))
            val got = ArrayList<String>()
            reads(s, "other", got)
            s.rig.packets()
            var id = 0
            while (s.facts.none { it is MqttStoreFull }) {
                s.arrives(q1(++id), "old", "x".repeat(30))
                assertTrue(id < 10, "it fills up")
            }
            val warned = s.facts.indexOfFirst { it is MqttStoreNearlyFull }
            assertTrue(warned in 0 until s.facts.indexOfFirst { it is MqttStoreFull }, "warned before: ${s.facts}")
            for (fact in s.facts.filter { it is MqttStoreNearlyFull || it is MqttStoreFull }) {
                val most = if (fact is MqttStoreNearlyFull) fact.most else (fact as MqttStoreFull).most
                assertEquals("old", assertIs<MostUnread.Filter>(most).filter.toString())
            }
            // Two places of the window of four are taken by what the store has no room for, and what comes behind waits in vain.
            s.arrives(q1(++id), "old", "x".repeat(30))
            s.rig.packets()
            for (i in 1..2) s.arrives(q1(++id), "other", "$i")
            assertEquals(emptyList(), s.rig.packets(), "nothing is acknowledged any more")

            val dropped = assertIs<DropResult.Dropped>(drops(s, "old"))
            assertEquals(id - 2, dropped.messages, "also those the store had no room for")
            for (i in 3..9) s.arrives(q1(++id), "other", "$i")
            assertEquals((1..9).map { "$it" }, got)
            assertEquals(emptyList(), s.engine.packets())
        }

    @Test
    fun theWarningComesOncePerCrossingAndAgainAfterTheStoreFellClearlyBelow() =
        runTest {
            // One entry is the subscription.
            val s = next(subscribed("old"), StoreBounds(entries = 13, bytes = Long.MAX_VALUE), warnAt = WarnAt.Half)
            val got = ArrayList<String>()

            fun warnings() = s.facts.count { it is MqttStoreNearlyFull }
            for (i in 1..5) s.arrives(q1(i), "old", "a")
            assertEquals(0, warnings(), "six of thirteen")
            s.arrives(q1(6), "old", "a")
            assertEquals(1, warnings(), "seven")
            for (i in 7..9) s.arrives(q1(i), "old", "a")
            assertEquals(1, warnings(), "it stays above")
            val reader = reads(s, "old", got)
            assertEquals(9, got.size)
            assertEquals(1, warnings())
            reader.cancel()
            s.answers()
        }

    @Test
    fun theMarksOfAWarning() {
        assertEquals(listOf(1L, 1L, 2L, 3L, 75L), listOf(0L, 1L, 2L, 4L, 100L).map { WarnAt.ThreeQuarters.of(it) })
        assertTrue(WarnAt.NineTenths.of(Long.MAX_VALUE) > 0)
    }
}

class KeptSession311Test : KeptSessionTests<Unit>(V311)

class KeptSession5Test : KeptSessionTests<DisconnectReason>(V5) {
    private fun StoredClient<DisconnectReason>.arrivesFor(
        id: Int,
        topic: String,
        text: String,
        vararg subscriptions: Int,
    ) {
        val properties = PublishProperties.None.withSubscriptionIdentifiers(SubscriptionIdentifiers.of(subscriptions))
        rig.feed(RequestRig.publishWith(q1(id), topic, text, properties))
        answers()
    }

    /** 5.0 names the subscriptions a message is for, so a shared one's copy is told from the plain one's, though both match the topic. */
    @Test
    fun aSharedSubscriptionIsCountedAndDroppedByWhatTheServerNames() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            reads(first, "t")
            reads(first, "\$share/g/t")
            val (plain, shared) =
                listOf("t", "\$share/g/t").map { key ->
                    first.rig.mqtt.core.book
                        .snapshot()
                        .find(key)
                        .id
                }
            first.goes()
            val s = next(disk)
            s.arrivesFor(1, "t", "p", plain)
            s.arrivesFor(2, "t", "s", shared)
            s.arrivesFor(3, "t", "b", plain, shared)
            assertEquals(2 to 2, s.kept("t")!!.unread.count() to s.kept("\$share/g/t")!!.unread.count())
            assertEquals(1, assertIs<DropResult.Dropped>(drops(s, "\$share/g/t")).messages, "the one only it is for")
            assertEquals(listOf("p", "b"), s.texts())
            assertTrue("24" + "73686172652f672f74" in s.rig.packets().single { it.startsWith("a2") }, "UNSUBSCRIBE names the whole filter")
        }
}
