@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a client reads from its store is given back, once, by whoever has it when no client comes of it, however far the opening was. */
class OpenRefusedMemoryTests : KeptSessionBench<DisconnectReason>(V5) {
    /** Every kind of thing a session leaves: our own messages, some that wait, one that is handled, and some of a filter that is being dropped. */
    private suspend fun TestScope.disk(): InMemoryRecords {
        val disk = subscribed("t", "old", "read")
        val s = next(disk)
        s.arrives(q2(1), "read", "h")
        reads(s, "read")
        for (i in 2..3) s.arrives(q1(i), "t", "w")
        for (i in 4..5) s.arrives(q1(i), "old", "d")
        s.publish("a", Confirmed.AtLeastOnce)
        s.publish("b", Confirmed.ExactlyOnce)
        s.answers()
        var old = EntryNumber(0)
        val subscriptions = ArrayList<EntryNumber>()
        s.engine.recover(STORE_KEY) { if (it is StoredRecord.Opened && it.kind == EntryKind.Subscription) subscriptions += it.entry }
        for (entry in subscriptions) {
            val _ = s.engine.read(STORE_KEY, entry) { bytes -> if (bytes.remaining() == 5 + "old".length) old = entry }
        }
        assertTrue(old.raw > 0, "the subscription of the filter that is dropped")
        val _ = s.engine.note(STORE_KEY, old, EntryNote.Dropped, Place(3))
        s.engine.endOfPass()
        return disk
    }

    private inner class App(
        private val test: TestScope,
        private val disk: InMemoryRecords,
        private val around: (MqttStoreEngine) -> MqttStoreEngine,
    ) {
        private val clock = VirtualClock()
        val memory = AuditedMemory(BufferFactory.managed())
        val owner = TestOwner(test)
        private val inner = InMemoryStore(BufferFactory.managed(), StoreBounds.Unbounded, Int.MAX_VALUE, disk)
        private val store =
            MqttStore.Kept(
                STORE_KEY.broker,
                MqttStoreEngineFactory { settler ->
                    val opened = assertIs<StoreOpening.Opened>(inner.open(settler))
                    StoreOpening.Opened(around(opened.engine), opened.tail)
                },
            )

        suspend fun open(limits: Limits = Limits.Default): Outcome<Mqtt5, Failure> =
            owner.scope.connectMqtt5(
                LeavableDials(VirtualTransport(clock, memory)),
                Mqtt5Connect("rig").withKeepAlive(KeepAlive.seconds(0)),
                MqttSettings.Default.withLimits(limits),
                pump = owner.dispatcher,
                store = store,
            )

        suspend fun open311(): Outcome<Mqtt, Failure> =
            owner.scope.connectMqtt(
                LeavableDials(VirtualTransport(clock, memory)),
                Mqtt311Connect("rig"),
                pump = owner.dispatcher,
                store = store,
            )

        suspend fun assertAllGivenBack(what: String) {
            test.testScheduler.runCurrent()
            assertEquals(0 to 0, memory.live to memory.freedTwice, "$what: buffers still out, and given back twice")
            assertIs<StoreOpening.Opened>(inner.open { _, _ -> Settle.Settled }, "$what: the store is free").engine.close()
        }
    }

    /** That a sweep over the reads met packets that were copied by then: without one it shows nothing. */
    private fun assertCopied(made: Int) = assertTrue(made > 0, "nothing was copied: the sweep proves nothing")

    private suspend fun TestScope.app(around: (MqttStoreEngine) -> MqttStoreEngine = { it }) = App(this, disk(), around)

    /** The control: the client that does come of it gives everything back at its end. */
    @Test
    fun aClientThatWasOpenedGivesEverythingBackAtItsEnd() =
        runTest {
            val app = app()
            val mqtt = app.open().fold({ it }, { error("$it") })
            testScheduler.runCurrent()
            assertTrue(app.memory.live > 0)
            mqtt.close()
            app.assertAllGivenBack("closed")
        }

    @Test
    fun anOwnerThatEndedWhileTheSessionWasReadLeaksNothing() =
        runTest {
            lateinit var app: App
            app =
                app {
                    object : MqttStoreEngine by it {
                        override suspend fun recover(
                            session: SessionKey,
                            each: (StoredRecord) -> Unit,
                        ): Recovered {
                            val _ = app.owner.scope.shutdown(Shutdown.Immediate)
                            return it.recover(session, each)
                        }
                    }
                }
            app.open().fold({ error("opened") }, { assertTrue(it !is MqttStoreRefused, "the owner refused, not the store: $it") })
            app.assertAllGivenBack("the owner ended")
        }

    @Test
    fun aSessionOverTheLimitsLeaksNothing() =
        runTest {
            val app = app()
            app.open(Limits.Default.withMaxInFlightOps(3)).fold({ error("opened") }, {
                assertIs<StoreFailure.OverLimits>(assertIs<MqttStoreRefused>(it).why)
            })
            app.assertAllGivenBack("over the limits")
        }

    @Test
    fun aSessionOfTheOtherVersionLeaksNothing() =
        runTest {
            val app = app()
            app.open311().fold({ error("opened") }, { assertIs<StoreFailure.OtherVersion>(assertIs<MqttStoreRefused>(it).why) })
            app.assertAllGivenBack("the other version")
        }

    @Test
    fun settingsThatThrowLeakNothing() =
        runTest {
            val app = app()
            assertFailsWith<InFlightTooFew> { app.open(Limits.Default.withMaxInFlightOps(2)) }
            app.assertAllGivenBack("settings that throw")
        }

    /** What reading one entry does instead of giving its bytes. */
    private class Stumbles(
        private val engine: MqttStoreEngine,
        private val atRead: Int,
        private val instead: suspend (read: (ReadBuffer) -> Unit) -> StoreFailure.AtWork,
    ) : MqttStoreEngine by engine {
        var reads = 0

        override suspend fun <R> read(
            session: SessionKey,
            entry: EntryNumber,
            block: (ReadBuffer) -> R,
        ): StoreRead<R> {
            if (++reads != atRead) return engine.read(session, entry, block)
            var given: StoreRead<R> = StoreRead.Gone
            val why = instead { given = StoreRead.Read(block(it)) }
            return if (given is StoreRead.Read) given else StoreRead.Failed(why)
        }
    }

    private val gone = StoreFailure.Damaged("the test")

    @Test
    fun aStoreThatFailsAtAnyReadLeaksNothing() =
        runTest {
            lateinit var counts: Stumbles
            app { Stumbles(it, Int.MAX_VALUE) { gone }.also { s -> counts = s } }.open().fold({ it.close() }, { error("$it") })
            assertEquals(READS, counts.reads, "the sweeps go over every read")
            var made = 0
            for (at in 1..READS) {
                val app = app { Stumbles(it, at) { gone } }
                app.open().fold({ error("opened") }, { assertIs<StoreFailure.Damaged>(assertIs<MqttStoreRefused>(it).why) })
                app.assertAllGivenBack("failed at read $at")
                made += app.memory.made
            }
            assertCopied(made)
        }

    /** Whatever is stored instead of an entry: the client is refused, or opened and closed again. */
    @Test
    fun anEntryThatIsNotWhatItWasLeaksNothing() =
        runTest {
            var made = 0
            for (at in 1..READS) {
                for (garbage in listOf("\u0032\u0005\u0000\u0009", "\u0032\u0000", "zz")) {
                    val app = app { Stumbles(it, at) { read -> gone.also { read(garbage.toReadBuffer()) } } }
                    app.open().fold({ it.close() }, { assertIs<MqttStoreRefused>(it) })
                    app.assertAllGivenBack("other bytes at read $at")
                    made += app.memory.made
                }
            }
            assertCopied(made)
        }

    @Test
    fun aCallerThatLeavesAtAnyReadLeaksNothing() =
        runTest {
            var made = 0
            for (at in 1..READS) {
                val waits = CompletableDeferred<Unit>()
                val app =
                    app {
                        Stumbles(it, at) {
                            waits.complete(Unit)
                            awaitCancellation()
                        }
                    }
                val caller = backgroundScope.launch { val _ = app.open() }
                testScheduler.runCurrent()
                assertTrue(waits.isCompleted, "there is a read $at")
                caller.cancel()
                app.assertAllGivenBack("left at read $at")
                made += app.memory.made
            }
            assertCopied(made)
        }

    private companion object {
        /** The session, three subscriptions, one handled message, four that wait and two of ours. */
        const val READS = 11
    }
}
