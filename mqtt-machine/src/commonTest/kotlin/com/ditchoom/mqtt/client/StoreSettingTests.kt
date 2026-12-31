@file:OptIn(MqttEngineApi::class, EngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.store.Discarding
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreTail
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encodeFacts
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** `connectMqtt5(…, store = …)`: the store as an application gives it, over a virtual clock and a scripted broker. */
class StoreSettingTests {
    private val broker = BrokerEndpoint("broker.test:1883")
    private val topic = TopicName.of("t")
    private val connect = Mqtt5Connect("setting").withKeepAlive(KeepAlive.seconds(0))

    /** An application on one device: its owner, its network, its calendar. */
    private inner class App(
        private val test: TestScope,
    ) {
        val clock = VirtualClock()

        /** The network of the client opened last: a dial that an earlier one gave up stays with its own. */
        var transport = VirtualTransport(clock)

        /** What the transport's config observes. */
        var watching: Watch = Watch.Off
        val owner = TestOwner(test)
        var calendar = Instant.fromEpochMilliseconds(1_000_000)
        val repaired = CompletableDeferred<Long>()
        val wall =
            object : kotlin.time.Clock {
                override fun now(): Instant = calendar
            }
        val scope = ConnectionScope(test.backgroundScope, owner.config, OnThrow.Cut)

        fun step() = test.testScheduler.runCurrent()

        suspend fun open(
            store: MqttStore<*>,
            connect: Mqtt5Connect = this@StoreSettingTests.connect,
            limits: Limits = Limits.Default,
        ): Outcome<Mqtt5<*>, Failure> {
            transport = VirtualTransport(clock).also { it.watching = watching }
            return scope
                .connectMqtt5(
                    LeavableDials(transport),
                    connect,
                    store,
                    MqttSettings.Default
                        .withLimits(
                            limits,
                        ).withObserver(Observer { if (it is MqttStoreRepaired) repaired.complete(it.bytes) }),
                    pump = owner.dispatcher,
                ).also { step() }
        }

        suspend fun opened(store: MqttStore<*>) = open(store).fold({ it }, { error("not opened: $it") })

        suspend fun refused(
            store: MqttStore<*>,
            connect: Mqtt5Connect = this@StoreSettingTests.connect,
            limits: Limits = Limits.Default,
        ): StoreFailure.Refusal {
            val why = open(store, connect, limits).fold({ error("opened") }, { assertIs<MqttStoreRefused>(it).why })
            assertEquals(0, transport.dials, "nothing is dialled")
            return why
        }

        fun link(present: SessionPresent): MachineHarness {
            val link = transport.open()
            link.writtenHex()
            link.feed(V5.connAck(present, 0xFFFF))
            step()
            return link
        }
    }

    @Test
    fun oneClientAfterTheOtherGoesOnWithTheSameSession() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            val handle = first.publishTracked(topic, payload("a"), Confirmed.AtLeastOnce)
            app.step()
            first.close()
            app.step()
            assertIs<PublishResult.QueuedInStore>(assertIs<PublishState.Ended.Failed>(handle.state.value).result)

            val second = app.opened(store)
            assertEquals(1, second.core.unsettled())
            val link = app.link(SessionPresent.Absent)
            assertEquals("a", StoredClient.letter(link.writtenHex()))
        }

    @Test
    fun twoClientsAtOnceAreOneTooMany() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            assertEquals(StoreFailure.InUse, app.refused(store))
            first.close()
            app.step()
            app.opened(store)
        }

    /** Whoever waited for a client to be over may open its store in the next line. */
    @Test
    fun theStoreIsFreeWhenTheOwnersEndReturns() =
        runTest {
            for (how in listOf(Shutdown.Immediate, Shutdown.Graceful(1.seconds))) {
                val app = App(this)
                val store = MqttStore.inMemory(broker, calendar = app.wall)
                app.opened(store)
                val link = app.link(SessionPresent.Absent)
                val ended = async { app.scope.shutdown(how) }
                app.step()
                if (!link.isEnded) link.finish()
                app.step()
                ended.await()
                assertIs<StoreOpening.Opened>(assertIs<MqttStore.Kept>(store).engine.open { _, _ -> Settle.Settled }, "$how")
            }
        }

    /** A store that takes its time to close holds up the end, not the next opening. */
    @Test
    fun theBlocksEndWaitsForTheStoreToClose() =
        runTest {
            val app = App(this)
            val written = CompletableDeferred<Unit>()
            val live = CompletableDeferred<Unit>()
            val slow =
                MqttStoreEngineFactory { settler ->
                    val opened = assertIs<StoreOpening.Opened>(InMemoryStore(BufferFactory.managed()).open(settler))
                    val engine =
                        object : MqttStoreEngine by opened.engine {
                            override suspend fun close() {
                                written.await()
                                opened.engine.close()
                            }
                        }
                    StoreOpening.Opened(engine, opened.tail)
                }
            val ended =
                async {
                    val network = LeavableDials(app.transport)
                    app.scope.connectMqtt5(
                        network,
                        connect,
                        pump = app.owner.dispatcher,
                        store = MqttStore.Kept(broker, slow),
                    ) { live.await() }
                }
            app.step()
            val link = app.link(SessionPresent.Absent)
            live.complete(Unit)
            app.step()
            link.finish()
            app.step()
            assertTrue(!ended.isCompleted, "the store is still closing")
            written.complete(Unit)
            ended.await()
        }

    @Test
    fun everyReasonToRefuseIsSeenAndNothingIsDialled() =
        runTest {
            val app = App(this)
            val reasons =
                listOf(
                    StoreFailure.Damaged("segment 3"),
                    StoreFailure.NewerFormat(2, 1),
                    StoreFailure.StorageFailed(IllegalStateException("no such directory")),
                )
            for (why in reasons) {
                val refusing = MqttStore.Kept(broker, MqttStoreEngineFactory { StoreOpening.Refused(why) })
                assertEquals<StoreFailure>(why, app.refused(refusing))
            }
            // The application decides to go on without the session.
            val without = app.opened(MqttStore.None)
            app.link(SessionPresent.Absent)
            assertIs<MqttConnection.Connected>(without.connection.value)
        }

    @Test
    fun aSessionOfTheOtherVersionIsRefusedAndLeftAsItIs() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val old =
                app.scope
                    .connectMqtt(LeavableDials(app.transport), Mqtt311Connect("setting"), pump = app.owner.dispatcher, store = store)
                    .fold({ it }, { error("$it") })
            app.step()
            val link = app.transport.open()
            link.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
            app.step()
            old.close()
            app.step()
            link.finish()
            app.step()
            val why = assertIs<StoreFailure.OtherVersion>(app.refused(store))
            assertEquals("V311 V5", "${why.stored} ${why.asked}")
            // The refusal let go of the store.
            app.scope
                .connectMqtt(LeavableDials(app.transport), Mqtt311Connect("setting"), pump = app.owner.dispatcher, store = store)
                .fold({ it }, { error("$it") })
        }

    /** A store under a session that ends with its connection has nothing to go on with, and its queue would promise what cannot be. */
    @Test
    fun aSessionThatIsNotKeptIsRefusedWithAStore() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            assertSame(StoreFailure.SessionNotKept, app.refused(store, connect.withSessionPolicy(SessionPolicy.AlwaysClean)))
            val ends = connect.withProperties(ConnectProperties.Default.withSessionExpiry(Interval.seconds(0)))
            assertSame(StoreFailure.SessionNotKept, app.refused(store, ends))
            val old = Mqtt311Connect("setting").withSessionPolicy(SessionPolicy.AlwaysClean)
            val refused = app.scope.connectMqtt(LeavableDials(app.transport), old, pump = app.owner.dispatcher, store = store)
            assertSame(StoreFailure.SessionNotKept, refused.fold({ error("opened") }, { assertIs<MqttStoreRefused>(it).why }))
            val finite = connect.withProperties(ConnectProperties.Default.withSessionExpiry(Interval.seconds(60)))
            app.open(store, finite).fold({ it.close() }, { error("$it") })
        }

    // ── giving a session up ─────────────────────────────────────────────────────────────────────────────────────────

    /** What the session itself holds stands in the way: it is given up without being read, and a new one begins. */
    @Test
    fun aRefusedSessionCanBeDiscarded() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            repeat(5) { first.publishTracked(topic, payload("$it"), Confirmed.AtLeastOnce) }
            app.step()
            assertSame(DiscardResult.InUse, store.discardSession(ClientId("setting")))
            first.close()
            app.step()
            val few = Limits.Default.withMaxInFlightOps(4)
            assertIs<StoreFailure.OverLimits>(app.refused(store, limits = few))
            assertSame(DiscardResult.Discarded, store.discardSession(ClientId("somebody else")))
            assertIs<StoreFailure.OverLimits>(app.refused(store, limits = few), "that was another one's")
            assertSame(DiscardResult.Discarded, store.discardSession(ClientId("setting")))
            assertEquals(0, app.open(store, limits = few).fold({ it.outgoingCount }, { error("$it") }))
        }

    /** The engine cannot even open what is there. One that says so deletes it itself; one that does not is a typed refusal, not a claim. */
    @Test
    fun aStoreThatCannotBeReadIsDiscardedByItsEngine() =
        runTest {
            for (why in listOf<StoreFailure.AtOpen>(StoreFailure.Damaged("a segment"), StoreFailure.NewerFormat(9, 1))) {
                val app = App(this)
                val memory = InMemoryStore(BufferFactory.managed())
                var isReadable = false
                val deletes =
                    object : MqttStoreEngineFactory {
                        override suspend fun open(settler: PlaceSettler) =
                            if (isReadable) memory.open(settler) else StoreOpening.Refused(why)

                        override suspend fun discard(session: SessionKey): Discarding {
                            isReadable = true
                            return Discarding.Done
                        }
                    }
                val store = MqttStore.Kept(broker, deletes)
                assertSame<StoreFailure>(why, app.refused(store))
                assertSame(DiscardResult.Discarded, store.discardSession(ClientId("setting")))
                app.opened(store).close()

                val onlyRefuses = MqttStore.Kept(broker, { StoreOpening.Refused(why) })
                assertSame(why, assertIs<DiscardResult.StorageFailed>(onlyRefuses.discardSession(ClientId("setting"))).why)
            }
        }

    /** The storage fails while it forgets: that is said, not hidden. */
    @Test
    fun aDiscardThatTheStorageDoesNotDoIsNotCalledDone() =
        runTest {
            val why = StoreFailure.StorageFailed(IllegalStateException("gone"))
            val memory = InMemoryStore(BufferFactory.managed())
            val stops =
                MqttStoreEngineFactory { settler ->
                    val opened = assertIs<StoreOpening.Opened>(memory.open(settler))
                    val engine =
                        object : MqttStoreEngine by opened.engine {
                            override fun forget(
                                session: SessionKey,
                                done: Place,
                            ): Noted = Noted.Stopped(why)
                        }
                    StoreOpening.Opened(engine, opened.tail)
                }
            assertSame(why, assertIs<DiscardResult.StorageFailed>(MqttStore.Kept(broker, stops).discardSession(ClientId("setting"))).why)
        }

    @Test
    fun aClientWithoutANameHasNoSessionToKeep() =
        runTest {
            val app = App(this)
            assertEquals(StoreFailure.NoClientId, app.refused(MqttStore.inMemory(broker), Mqtt5Connect("")))
        }

    @Test
    fun moreThanTheLimitsAllowIsRefusedAndNothingIsLost() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            repeat(5) { first.publishTracked(topic, payload("$it"), Confirmed.AtLeastOnce) }
            app.step()
            first.close()
            app.step()
            val why = assertIs<StoreFailure.OverLimits>(app.refused(store, limits = Limits.Default.withMaxInFlightOps(4)))
            assertEquals(5 + ClientCore.CONTROL_PLACES to 4, why.needed to why.allowed)
            val enough = Limits.Default.withMaxInFlightOps(why.needed)
            assertEquals(5, app.open(store, limits = enough).fold({ it.core.unsettled() }, { error("$it") }))
        }

    /** A message keeps its packet identifier, and that has to fit too: the refusal names a number that is enough. */
    @Test
    fun oneMessageWithAHighIdentifierSaysHowManyOperationsItNeeds() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            val handles = List(70) { first.publishTracked(topic, payload("m"), Confirmed.AtLeastOnce) }
            app.step()
            for (h in handles.dropLast(1)) assertEquals(Cancellation.Cancelled, h.cancel())
            app.step()
            first.close()
            app.step()
            val why = assertIs<StoreFailure.OverLimits>(app.refused(store, limits = Limits.Default.withMaxInFlightOps(64)))
            assertEquals(70 to 64, why.needed to why.allowed)
            val enough = Limits.Default.withMaxInFlightOps(why.needed)
            assertEquals(1, app.open(store, limits = enough).fold({ it.core.unsettled() }, { error("$it") }))
        }

    /** The flight recorder of the transport's config has the store's facts, and they say everything after a write and a read. */
    @Test
    fun theRecordersRingHasTheStoresFactsAndTheyOutliveAFile() =
        runTest {
            val app = App(this)
            val recorder = Recorder(1_000_000.bytes, WhenFull.DropOldest)
            app.watching = Watch.of(listOf(Observation.Kept(AllLayers.Info, recorder)), InlineDrains, app.clock)
            val store = MqttStore.inMemory(broker, StoreBounds(entries = 4, bytes = Long.MAX_VALUE))
            val first = app.opened(store)
            var link = app.link(SessionPresent.Absent)
            launch { first.subscribe(TopicFilter.of("old/+"), QoS.AtLeastOnce) { awaitCancellation() } }.also {
                app.step()
                link.feed(V5.subAck(link.writtenHex().substring(4, 8).toInt(16), QoS.AtLeastOnce))
                app.step()
                first.close()
                app.step()
                link.finish()
                app.step()
                it.cancel()
            }
            val second = app.opened(store)
            link = app.link(SessionPresent.Present)
            for (i in 1..5) {
                link.feed(V5.publish(ClientRig.q1(i), "old/$i", "m"))
                app.step()
            }
            assertEquals(
                ReadBy.Nobody,
                second.kept
                    .subscriptions()
                    .single()
                    .readBy,
            )
            second.close()
            app.step()
            val file = recorder.recording().encodeFacts(BufferFactory.managed())
            val lines = assertIs<ReadBack.ForReading>(RecordingFile.read(file, BufferFactory.managed())).lines

            fun line(fact: String) = lines.filter { "$fact(" in it }.also { assertTrue(it.isNotEmpty(), "$fact in $lines") }.first()
            line("MqttStoreNearlyFull").let {
                assertTrue("3 of 4 entries" in it, it)
                assertTrue("most=MostUnread(old/+, UnreadMessages(3," in it, it)
            }
            line("MqttStoreFull").let {
                assertTrue("StoreLimit.Entries(allowed=4, held=4)" in it, it)
                assertTrue("acknowledgements=stop" in it, it)
                assertTrue("most=MostUnread(old/+" in it, it)
            }
            line("MqttMessagesUnread").let {
                assertTrue("messages=1" in it && "oldest=old/1" in it && "moment=Arrived" in it, it)
            }
            recorder.release()
        }

    @Test
    fun anEndThatWasCutOffIsTold() =
        runTest {
            val app = App(this)
            val torn =
                MqttStoreEngineFactory { settler ->
                    StoreOpening.Opened(
                        assertIs<StoreOpening.Opened>(InMemoryStore(BufferFactory.managed()).open(settler)).engine,
                        StoreTail.CutOff(17),
                    )
                }
            app.opened(MqttStore.Kept(broker, torn))
            assertEquals(17, app.repaired.await())
        }

    /** The calendar goes on while no program runs. */
    @Test
    fun anExpiryIntervalIsCountedOnTheCalendarOfTheOwner() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            val first = app.opened(store)
            val expiring = PublishProperties.None.withMessageExpiry(Interval.seconds(10))
            first.core.publishTracked(topic, payload("a"), QoS.AtLeastOnce, Retain.NotRetained, expiring)
            app.step()
            first.close()
            app.step()
            app.calendar += 4.seconds
            app.opened(store)
            val sent = app.link(SessionPresent.Absent).writtenHex()
            assertTrue("0200000006" in sent, "6 of its 10 seconds are left: $sent")
        }

    /** Opening is slow, and its caller leaves: whatever was opened is let go of. */
    @Test
    fun aCallerThatLeavesWhileTheSessionIsReadLetsGoOfTheStore() =
        runTest {
            val app = App(this)
            val inner = InMemoryStore(BufferFactory.managed())
            val reads = CompletableDeferred<Unit>()
            val slow =
                MqttStoreEngineFactory { settler ->
                    val opened = assertIs<StoreOpening.Opened>(inner.open(settler))
                    val engine =
                        object : MqttStoreEngine by opened.engine {
                            override suspend fun recover(
                                session: SessionKey,
                                each: (StoredRecord) -> Unit,
                            ): Recovered {
                                reads.complete(Unit)
                                awaitCancellation()
                            }
                        }
                    StoreOpening.Opened(engine, opened.tail)
                }
            val caller = backgroundScope.launch { app.open(MqttStore.Kept(broker, slow)) }
            reads.await()
            caller.cancel()
            app.step()
            assertIs<StoreOpening.Opened>(inner.open { _, _ -> Settle.Settled })
        }

    /** The acknowledgement of the last run's message ends it for good: a third client finds nothing. */
    @Test
    fun whatTheBrokerAcknowledgedIsOver() =
        runTest {
            val app = App(this)
            val store = MqttStore.inMemory(broker, calendar = app.wall)
            app.opened(store).also {
                it.publishTracked(topic, payload("a"), Confirmed.AtLeastOnce)
                app.step()
                it.close()
                app.step()
            }
            val second = app.opened(store)
            val link = app.link(SessionPresent.Absent)
            val publish = link.writtenHex()
            link.feed(V5.ack(PacketType.PubAck, publish.substring(10, 14).toInt(16), 0))
            app.step()
            second.close()
            app.step()
            link.finish()
            app.step()
            assertEquals(0, app.opened(store).core.unsettled())
        }
}
