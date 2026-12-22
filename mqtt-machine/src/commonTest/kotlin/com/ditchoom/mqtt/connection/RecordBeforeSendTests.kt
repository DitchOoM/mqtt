@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.MqttStoreStopped
import com.ditchoom.mqtt.client.StoreIsFull
import com.ditchoom.mqtt.client.StoreIsStopped
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreLimit
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A QoS 1/2 PUBLISH leaves after its record is stored, never before. The order is forced: the store answers when the test says so
 * ([Process.storeAnswers]), as a disk does some time after the pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class RecordBeforeSendTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private suspend fun process(
        records: InMemoryRecords = InMemoryRecords(),
        memory: BufferFactory = BufferFactory.managed(),
        bounds: StoreBounds = StoreBounds.Unbounded,
        maxPerPass: Int = Int.MAX_VALUE,
    ): Process<C> = Process.open(proto, records, memory, bounds, maxPerPass)

    private fun pub(
        delivery: Delivery,
        payload: String,
    ) = proto.publish(delivery, "t/a", payload).hex()

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    private fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

    @Test
    fun aPublishWaitsForItsRecord() =
        runTest {
            for (qos in listOf(QoS.AtLeastOnce, QoS.ExactlyOnce)) {
                val p = process()
                p.rig.live()
                val op = p.publish(qos)
                repeat(3) { p.pass() }
                assertEquals("", p.rig.written(), "$qos: its record is not stored yet")
                assertEquals(emptyList(), op.rec.milestones)
                p.storeAnswers()
                val packet = pub(if (qos == QoS.AtLeastOnce) q1(op.packetId) else q2(op.packetId), "p")
                assertEquals(packet, p.rig.written(), "$qos: stored, so it leaves")
                assertEquals(listOf(packet), p.engine.packets(), "$qos: the record is the packet")
            }
        }

    /**
     * The process dies at each point of a QoS 2 publish. A restarted session numbers from 1 again: if the broker may hold identifier 1,
     * the store must know it, or the broker takes the next message under it for a repetition of the first and drops it.
     */
    @Test
    fun aMessageAfterARestartIsNotTakenForTheOneBeforeIt() =
        runTest {
            val points =
                listOf<Pair<String, (Process<C>) -> Unit>>(
                    "placed" to { p -> p.place(QoS.ExactlyOnce, "first") },
                    "appended" to { p -> p.publish(QoS.ExactlyOnce, payload = "first") },
                    "stored" to { p ->
                        p.publish(QoS.ExactlyOnce, payload = "first")
                        p.storeAnswers()
                    },
                )
            for ((point, until) in points) {
                // The records of the first process die with it unless its store answered: nothing else was promised.
                val disk = InMemoryRecords()
                val first = process(disk)
                first.rig.live()
                until(first)
                val atBroker = first.rig.written()
                val stored = if (point == "stored") disk else InMemoryRecords()

                val second = process(stored)
                val known = second.engine.packets()
                second.rig.live(if (known.isEmpty()) SessionPresent.Absent else SessionPresent.Present)
                val op = second.publish(QoS.ExactlyOnce, payload = "second")
                second.storeAnswers()
                val again = known.map { pub(q2(1).redelivered(), "first") }
                assertEquals(again.joinToString("") + pub(q2(op.packetId), "second"), second.rig.written(), point)
                assertEquals(known.size + 1, op.packetId, "an identifier no stored message has")
                // Nothing had left, or what had left is known.
                assertEquals(
                    if (point == "stored") known.single() else "",
                    atBroker,
                    "died when $point: the broker holds identifier 1 of 'first', the restarted session does not know it, and 'second' is lost",
                )
            }
        }

    @Test
    fun manyPublishesOfOnePassAreOneCommitAndLeaveTogetherInOrder() =
        runTest {
            val p = process()
            p.rig.live()
            val ops = (1..20).map { p.place(if (it % 2 == 0) QoS.AtLeastOnce else QoS.ExactlyOnce, "m$it") }
            p.pass()
            assertEquals("", p.rig.written())
            assertEquals(1, p.commits, "commits for 20 messages placed before one pass")
            p.storeAnswers()
            val expected = ops.mapIndexed { i, op -> pub(if (i % 2 == 1) q1(op.packetId) else q2(op.packetId), "m${i + 1}") }
            assertEquals(expected.joinToString(""), p.rig.written(), "all in the one pass after the store answered")
            assertEquals(expected, p.engine.packets())
        }

    @Test
    fun aPassTheStoreHasNoRoomForBecomesTwo() =
        runTest {
            val p = process(maxPerPass = 3)
            p.rig.live()
            val ops = (1..7).map { p.place(QoS.AtLeastOnce, "m$it") }
            p.pass()
            assertEquals(3, p.commits)
            p.storeAnswers()
            assertEquals(ops.mapIndexed { i, op -> pub(q1(op.packetId), "m${i + 1}") }.joinToString(""), p.rig.written())
        }

    @Test
    fun whatIsPlacedBehindAWaitingPublishKeepsItsOrder() =
        runTest {
            val p = process()
            p.rig.live()
            val op = p.publish(QoS.AtLeastOnce, payload = "stored first")
            p.publish(QoS.AtMostOnce, payload = "after it")
            assertEquals("", p.rig.written())
            p.storeAnswers()
            assertEquals(pub(q1(op.packetId), "stored first") + pub(Delivery.AtMostOnce, "after it"), p.rig.written())
        }

    @Test
    fun aPublishWhoseLinkBrokeWhileItWaitedLeavesOnTheNextOneStoredOnce() =
        runTest {
            val p = process()
            p.rig.live()
            val op = p.publish(QoS.ExactlyOnce)
            p.rig.link.lose()
            p.rig.live(SessionPresent.Present)
            assertEquals("", p.rig.written())
            p.storeAnswers()
            assertEquals(pub(q2(op.packetId), "p"), p.rig.written())
            assertEquals(1, p.engine.packets().size)
        }

    @Test
    fun aPublishTakenBackWhileItWaitsNeverLeaves() =
        runTest {
            val p = process()
            p.rig.live()
            val op = p.publish(QoS.AtLeastOnce)
            assertTrue(op.claimForTakeBack(op.generation()))
            p.settle()
            assertEquals("", p.rig.written())
            assertEquals(MqttOutcome.NOT_SENT_TAKEN_BACK, op.rec.settled?.kind)
        }

    /** The other tests end each pass themselves; here the session runs on a transport and does it. */
    @Test
    fun aRunningSessionCommitsItsPassAndSendsInTheNext() =
        runTest {
            lateinit var records: Records.In
            val opening =
                InMemoryStore(BufferFactory.managed()).open { place, how -> records.settle(place, how) }
            val engine = assertIs<StoreOpening.Opened>(opening).engine
            records = Records.In(engine, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("rig"), StoredSession.Empty)
            val transport = VirtualTransport(VirtualClock())
            val machines =
                MqttMachines(
                    proto.wire(0, SessionStart.Resume, 16),
                    Limits.Default,
                    RecordingInbound(),
                    15.seconds,
                    5.seconds,
                    memory = BufferFactory.managed(),
                    records = records,
                )
            val session = Session(machines, Limits.Default, Reconnect.Never)
            machines.serve(session)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { session.runOn(transport) }
            val link = transport.open()
            link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            link.discardOutput()
            val op = RecPublish(machines, proto.publishBody("t/a", "p", QoS.ExactlyOnce), QoS.ExactlyOnce)
            session.reserve(op, { fail("full") }, { fail("ended: $it") }) { seq ->
                op.placed(session, seq)
                session.submit(seq)
            }
            testScheduler.runCurrent()
            assertEquals(pub(q2(op.packetId), "p"), link.writtenBytes().hex())
            assertEquals(listOf(pub(q2(op.packetId), "p")), engine.packets())
        }

    /** From the moment the store stops: QoS 0 goes on, what is stored is sent, and every other QoS 1/2 publish is told the same reason. */
    @Test
    fun aStoreThatStopsRefusesWhatItCannotKeepAndTheSessionGoesOn() =
        runTest {
            val p = process(memory = FailingMemory(left = 2))
            p.rig.live()
            val kept = p.publish(QoS.AtLeastOnce, payload = "kept")
            val refused = listOf(p.publish(QoS.ExactlyOnce), p.publish(QoS.AtLeastOnce))
            p.publish(QoS.AtMostOnce, payload = "q0")
            p.storeAnswers()
            assertEquals(pub(q1(kept.packetId), "kept") + pub(Delivery.AtMostOnce, "q0"), p.rig.written())
            for (op in refused) {
                assertEquals(MqttOutcome.NOT_STORED, op.rec.settled?.kind)
                val why = assertIs<StoreIsStopped>(assertIs<Recording.Refused>(op.recording).failure()).why
                assertSame(p.told.single().why, why, "the observer is told once, each caller the same")
                assertIs<StoreFailure.StorageFailed>(why)
            }
            val later = p.publish(QoS.AtLeastOnce)
            assertEquals(MqttOutcome.NOT_STORED, later.rec.settled?.kind)
            assertEquals(1, p.told.size)
            assertTrue(!p.rig.link.isEnded, "the link stays")
        }

    @Test
    fun aRecordTheStoreAbandonsAfterItTookItIsNeverSent() =
        runTest {
            val p = process(memory = FailingMemory(left = 2))
            p.rig.live()
            // One pass: the first record is taken, the second one stops the store before the commit.
            val taken = p.place(QoS.ExactlyOnce, "taken")
            val second = p.place(QoS.ExactlyOnce, "fails")
            p.pass()
            p.storeAnswers()
            assertEquals("", p.rig.written())
            assertEquals(MqttOutcome.STILL_STORED, taken.rec.settled?.kind)
            assertEquals(MqttOutcome.NOT_STORED, second.rec.settled?.kind)
            assertEquals(1, p.told.size)
        }

    @Test
    fun aFullStoreRefusesWithItsNumbersAndTakesAgainOnceThereIsRoom() =
        runTest {
            val p = process(bounds = StoreBounds(entries = 1, bytes = Long.MAX_VALUE))
            p.rig.live()
            p.publish(QoS.AtLeastOnce)
            val refused = p.publish(QoS.AtLeastOnce)
            assertEquals(MqttOutcome.NOT_STORED, refused.rec.settled?.kind)
            val limit = assertIs<StoreIsFull>(assertIs<Recording.Refused>(refused.recording).failure()).limit
            assertEquals(1L to 1L, assertIs<StoreLimit.Entries>(limit).let { it.allowed to it.held })
            assertEquals(emptyList(), p.told, "a full store works on")
            p.engine.note(STORE_KEY, EntryNumber(2), EntryNote.Over, Place(Long.MAX_VALUE))
            p.engine.endOfPass()
            val taken = p.publish(QoS.AtLeastOnce)
            assertEquals(Recording.Pending, taken.recording)
        }
}

class RecordBeforeSend311Test : RecordBeforeSendTests<Unit>(V311)

class RecordBeforeSend5Test : RecordBeforeSendTests<DisconnectReason>(V5)
