@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.FailingMemory
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.connection.session
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a client with a store tells its callers: "not sent" only when the message cannot come back. The storage answers when the test
 * says so, so every order of "answered" and "ended" is forced. Virtual time.
 */
abstract class StoredClientTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("t")

    /** A client over a store, and when its storage answers. */
    private inner class Stored(
        val rig: ClientRig<C>,
        private val records: Records.In,
        val engine: MqttStoreEngine,
        private val waiting: ArrayDeque<Pair<Place, Settlement>>,
        val told: List<MqttStoreStopped>,
    ) {
        /** The storage answers everything until there is nothing more to say. */
        fun answers() {
            rig.step()
            while (waiting.isNotEmpty()) {
                while (waiting.isNotEmpty()) {
                    val (place, how) = waiting.removeFirst()
                    val _ = records.settle(place, how)
                }
                rig.step()
            }
        }

        suspend fun publish(
            text: String,
            qos: Confirmed = Confirmed.ExactlyOnce,
        ) = rig.mqtt.publishTracked(topic, payload(text), qos).also { rig.step() }

        val texts: suspend () -> List<String> = {
            engine.packets().map { hex -> hex.takeLast(2).chunked(2).joinToString("") { it.toInt(16).toChar().toString() } }
        }
    }

    private suspend fun stored(
        scope: TestScope,
        disk: InMemoryRecords = InMemoryRecords(),
        memory: BufferFactory = BufferFactory.managed(),
        bounds: StoreBounds = StoreBounds.Unbounded,
        settings: MqttSettings = MqttSettings.Default,
    ): Stored {
        val waiting = ArrayDeque<Pair<Place, Settlement>>()
        val settler =
            PlaceSettler { place, how ->
                waiting.addLast(place to how)
                Settle.Settled
            }
        val engine = assertIs<StoreOpening.Opened>(InMemoryStore(memory, bounds, Int.MAX_VALUE, disk).open(settler)).engine
        val told = ArrayList<MqttStoreStopped>()
        val watch = Watch.of(Observer { if (it is MqttStoreStopped) told += it }, InlineDrains)
        val records = Records.In(engine, STORE_KEY, { StoredAt(0) }, watch, Where.Session("client"), engine.session())
        return Stored(ClientRig(proto, scope, settings, records = records), records, engine, waiting, told)
    }

    private fun PublishHandle.result(): PublishResult.Unacked = assertIs<PublishState.Ended.Failed>(state.value).result

    private fun PublishHandle.isOpen() = state.value is PublishState.Open

    private fun endSession(s: Stored) {
        s.rig.mqtt.close()
        s.rig.step()
    }

    // ── queued while no link is up ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMessageQueuedOfflineIsStoredThenAndGoesOutInOrderWithTheOthers() =
        runTest {
            val s = stored(this)
            s.rig.start()
            s.publish("a")
            s.publish("b", Confirmed.AtLeastOnce)
            assertEquals(listOf("a", "b"), s.texts(), "stored with no link")
            s.answers()
            s.rig.reconnect()
            s.publish("c")
            assertEquals(listOf("a", "b", "c"), s.texts(), "one order")
            assertEquals(2, s.rig.packets().size, "c waits for its record")
            s.answers()
            assertEquals(1, s.rig.packets().size)
        }

    @Test
    fun messagesQueuedOfflineOutliveTheProcess() =
        runTest {
            val disk = InMemoryRecords()
            val first = stored(this, disk)
            first.rig.start()
            for (text in listOf("a", "b", "c")) first.publish(text)
            // The process dies here: nothing more of it runs.
            val second = stored(this, disk)
            second.rig.start()
            second.publish("d")
            second.answers()
            second.rig.reconnect()
            assertEquals(
                listOf("a", "b", "c", "d"),
                second.rig.packets().map {
                    it
                        .takeLast(2)
                        .toInt(16)
                        .toChar()
                        .toString()
                },
            )
        }

    /** What an earlier process left holds places as any message does, and gives them back. */
    @Test
    fun storedMessagesCountAgainstTheLimitUntilTheyAreOver() =
        runTest {
            val disk = InMemoryRecords()
            val first = stored(this, disk)
            first.rig.start()
            first.publish("a", Confirmed.AtLeastOnce)
            val two = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 2))
            val second = stored(this, disk, settings = two)
            second.rig.start()
            assertEquals(
                1,
                second.rig.mqtt.core
                    .unsettled(),
            )
            assertTrue(second.publish("b", Confirmed.AtLeastOnce).isOpen())
            assertIs<PublishQueueFull>(assertIs<PublishResult.NotSent>(second.publish("c", Confirmed.AtLeastOnce).result()).why)
            second.answers()
            second.rig.reconnect(SessionPresent.Present)
            for (packet in second.rig.packets()) second.rig.feed(proto.ack(PacketType.PubAck, second.rig.publishId(packet, "t"), 0))
            second.answers()
            assertEquals(
                0,
                second.rig.mqtt.core
                    .unsettled(),
            )
            assertEquals(emptyList(), second.engine.packets())
        }

    // ── NotSent stays true ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMessageTakenBackIsNotSentOnlyOnceTheStoreLetGoOfIt() =
        runTest {
            for (link in listOf(false, true)) {
                val s = stored(this)
                if (link) s.rig.live() else s.rig.start()
                val handle = s.publish("a")
                assertEquals(Retraction.TakenBack, handle.takeBack())
                s.rig.step()
                assertTrue(handle.isOpen(), "link=$link: a crash now would bring it back, yet it says ${handle.state.value}")
                s.answers()
                assertSame(PublishTakenBack, assertIs<PublishResult.NotSent>(handle.result()).why)
                assertEquals(emptyList(), s.engine.packets())
                assertEquals(
                    0,
                    s.rig.mqtt.core
                        .unsettled(),
                    "its place is free",
                )
                if (link) assertEquals(emptyList(), s.rig.packets())
            }
        }

    @Test
    fun aMessageTakenBackWhoseStoreStopsBeforeItLetGoIsStillStored() =
        runTest {
            for (link in listOf(false, true)) {
                val s = stored(this, memory = FailingMemory(left = 1))
                if (link) s.rig.live() else s.rig.start()
                val handle = s.publish("a")
                s.answers()
                if (link) {
                    // Written: too late.
                    assertEquals(Retraction.TooLate, handle.takeBack())
                    continue
                }
                assertEquals(Retraction.TakenBack, handle.takeBack())
                // In the pass that is to store "over", the storage fails.
                val refused = s.publish("b")
                s.answers()
                assertIs<PublishResult.NotSent>(refused.result(), "b was never taken")
                assertIs<PublishResult.StillStored>(handle.result(), "a may come back")
                assertEquals(1, s.told.size)
            }
        }

    @Test
    fun aStoreThatStopsSaysOfEachMessageWhetherItCanComeBack() =
        runTest {
            val s = stored(this, memory = FailingMemory(left = 1))
            s.rig.start()
            val taken = s.rig.mqtt.publishTracked(topic, payload("a"), Confirmed.ExactlyOnce)
            val refused = s.rig.mqtt.publishTracked(topic, payload("b"), Confirmed.ExactlyOnce)
            s.answers()
            assertIs<PublishResult.StillStored>(taken.result())
            val why = assertIs<PublishResult.NotSent>(refused.result()).why
            assertIs<Append.Stopped>(assertIs<StoreUnavailable>(why).why)
            assertEquals(1, s.told.size)
        }

    @Test
    fun aFullStoreSaysNotSentWithItsNumbers() =
        runTest {
            val s = stored(this, bounds = StoreBounds(entries = 1, bytes = Long.MAX_VALUE))
            s.rig.start()
            s.publish("a")
            val refused = s.publish("b")
            val why: Failure = assertIs<PublishResult.NotSent>(refused.result()).why
            assertIs<Append.StoreFull>(assertIs<StoreUnavailable>(why).why)
        }

    /** Close waits for nothing: what the store has, or may have, is said to be there, and nothing is erased. */
    @Test
    fun aSessionThatEndsLeavesItsQueuedMessagesInTheStoreAndSaysSo() =
        runTest {
            val disk = InMemoryRecords()
            val s = stored(this, disk)
            s.rig.start()
            val kept = s.publish("a")
            s.answers()
            val beingWritten = s.publish("b")
            endSession(s)
            assertIs<PublishResult.StillStored>(kept.result())
            assertIs<PublishResult.StillStored>(beingWritten.result())
            assertEquals(listOf("a", "b"), s.texts())
        }

    @Test
    fun aSessionThatEndsBeforeOverIsStoredSaysStillStored() =
        runTest {
            val s = stored(this)
            s.rig.start()
            val handle = s.publish("a")
            assertEquals(Retraction.TakenBack, handle.takeBack())
            s.rig.step()
            endSession(s)
            assertIs<PublishResult.StillStored>(handle.result())
        }

    @Test
    fun aWaitingCallerIsToldToo() =
        runTest {
            val s = stored(this)
            s.rig.start()
            val answer = backgroundScope.launchAnswer { s.rig.mqtt.publish(topic, payload("a"), Confirmed.AtLeastOnce) }
            s.rig.step()
            endSession(s)
            assertIs<PublishResult.StillStored>(answer())
        }

    /** What the storage has not written yet is the message's own memory: the next message, and the caller's own buffer, leave it alone. */
    @Test
    fun theStoreReadsTheMessagesOwnMemoryWhichNoOtherMessageTakesMeanwhile() =
        runTest {
            val memory = LiveBuffers()
            val waiting = ArrayDeque<Pair<Place, Settlement>>()
            val slow = SlowEngine { place, how -> waiting.addLast(place to how).let { Settle.Settled } }
            val records = Records.In(slow, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("client"), StoredSession.Empty)
            val rig = ClientRig(proto, this, records = records, memory = memory)
            rig.live()
            val before = memory.allocations
            val sizes = listOf(1, 100, 200, 17_000)
            for (size in sizes) {
                val handle = rig.mqtt.publishTracked(topic, payload("x".repeat(size)), Confirmed.AtLeastOnce)
                rig.step()
                assertEquals(Retraction.TakenBack, handle.takeBack())
                rig.step()
            }
            assertEquals(sizes.size, memory.allocations - before, "one buffer for each message, and none for its record")
            slow.write()
            for ((size, hex) in sizes.zip(slow.written)) {
                assertEquals("78".repeat(size), hex.takeLast(2 * size))
                assertEquals(rig.proto.publish(ClientRig.q1(sizes.indexOf(size) + 1), "t", "x".repeat(size)).hex(), hex, "$size bytes")
            }
            while (waiting.isNotEmpty()) {
                val (place, how) = waiting.removeFirst()
                val _ = records.settle(place, how)
            }
            rig.step()
        }

    @Test
    fun aMessageWhoseCallerWasToldAndThatWasSentIsOver() =
        runTest {
            val s = stored(this)
            s.rig.live()
            val handle = s.publish("a", Confirmed.AtLeastOnce)
            s.answers()
            val id = s.rig.publishId(s.rig.packets().single(), "t")
            s.rig.feed(proto.ack(PacketType.PubAck, id, 0))
            s.answers()
            assertIs<PublishState.Ended.Acked>(handle.state.value)
            assertEquals(emptyList(), s.engine.packets())
        }
}

/** Keeps what it is given and reads it when the test says so, as a store does that writes on another thread. */
private class SlowEngine(
    private val settler: PlaceSettler,
) : MqttStoreEngine {
    private val held = ArrayList<Pair<Place, ByteSegments>>()
    private val notes = ArrayList<Place>()
    val written = ArrayList<String>()
    override val state: StoreState get() = StoreState.Working

    override fun append(
        session: SessionKey,
        entry: EntryNumber,
        kind: EntryKind,
        bytes: ByteSegments,
        at: StoredAt,
        done: Place,
    ): Append {
        held += done to bytes
        return Append.Taken
    }

    override fun note(
        session: SessionKey,
        entry: EntryNumber,
        note: EntryNote,
        done: Place,
    ): Noted {
        notes += done
        return Noted.Taken
    }

    override fun forget(
        session: SessionKey,
        done: Place,
    ): Noted = note(session, EntryNumber(0), EntryNote.Over, done)

    override fun endOfPass() = Unit

    fun write() {
        for ((_, bytes) in held) {
            bytes.forEachRun { written += it.hex() }
            bytes.close()
        }
        val places = (held.map { it.first } + notes).sortedBy { it.raw ushr 2 }
        for (place in places) settler.settle(place, Settlement.Done)
        held.clear()
        notes.clear()
    }

    override suspend fun recover(
        session: SessionKey,
        each: (StoredRecord) -> Unit,
    ): Recovered = Recovered.NothingStored

    override suspend fun <R> read(
        session: SessionKey,
        entry: EntryNumber,
        block: (ReadBuffer) -> R,
    ): StoreRead<R> = StoreRead.Gone

    override suspend fun close() = Unit
}

class StoredClient311Test : StoredClientTests<Unit>(V311)

class StoredClient5Test : StoredClientTests<DisconnectReason>(V5) {
    @Test
    fun anExpiryIntervalGoesOnWhileNoProgramRuns() =
        runTest {
            val disk = InMemoryRecords()

            suspend fun client(wallMillis: Long): ClientRig<DisconnectReason> {
                lateinit var records: Records.In
                val opening =
                    InMemoryStore(BufferFactory.managed(), StoreBounds.Unbounded, Int.MAX_VALUE, disk).open {
                        p,
                        how,
                        ->
                        records.settle(p, how)
                    }
                val engine = assertIs<StoreOpening.Opened>(opening).engine
                records = Records.In(engine, STORE_KEY, { StoredAt(wallMillis) }, Watch.Off, Where.Session("client"), engine.session())
                return ClientRig(V5, this, records = records).also { it.start() }
            }
            val expiring = PublishProperties.None.withMessageExpiry(Interval.seconds(10))
            val first = client(1_000)
            (first.mqtt as Mqtt5).core.publishTracked(
                TopicName.of("t"),
                payload("a"),
                com.ditchoom.mqtt.QoS.AtLeastOnce,
                com.ditchoom.mqtt.Retain.NotRetained,
                expiring,
            )
            first.step()
            val second = client(5_000)
            second.reconnect(SessionPresent.Present)
            val sent = second.packets().single()
            assertTrue("0200000006" in sent, "6 of its 10 seconds are left: $sent")
        }

    /** A message whose lifetime ends while it waits is not sent, and that is said once it cannot come back. */
    @Test
    fun anExpiredMessageIsNotSentOnlyOnceTheStoreLetGoOfIt() =
        runTest {
            val waiting = ArrayDeque<Pair<Place, Settlement>>()
            val settler =
                PlaceSettler { place, how ->
                    waiting.addLast(place to how)
                    Settle.Settled
                }
            val engine = assertIs<StoreOpening.Opened>(InMemoryStore(BufferFactory.managed()).open(settler)).engine
            val records = Records.In(engine, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("client"), engine.session())
            val rig = ClientRig(V5, this, records = records)
            rig.start()
            val handle =
                (rig.mqtt as Mqtt5).core.publishTracked(
                    TopicName.of("t"),
                    payload("a"),
                    com.ditchoom.mqtt.QoS.AtLeastOnce,
                    com.ditchoom.mqtt.Retain.NotRetained,
                    PublishProperties.None.withMessageExpiry(Interval.seconds(10)),
                )
            rig.step()
            rig.clock.advance(11_000_000_000)
            rig.step()
            assertIs<PublishState.Open>(handle.state.value)
            while (waiting.isNotEmpty()) {
                val (place, how) = waiting.removeFirst()
                val _ = records.settle(place, how)
                rig.step()
            }
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(assertIs<PublishState.Ended.Failed>(handle.state.value).result).why)
            assertEquals(emptyList(), engine.packets())
        }
}
