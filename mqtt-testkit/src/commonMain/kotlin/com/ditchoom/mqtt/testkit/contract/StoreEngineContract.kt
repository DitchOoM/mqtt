@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.RecordKind
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The executable spec of [MqttStoreEngine]. A third party's engine subclasses it with its [MqttStoreEngineFactory] and
 * inherits one test per rule; the in-memory engine and any durable one must pass the same suite.
 */
@MqttEngineApi
abstract class StoreEngineContract(
    private val factory: MqttStoreEngineFactory,
) {
    private val alice = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("alice"))
    private val bob = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("bob"))

    /** What the engine settled, in order, with how. */
    private class Settled : PlaceSettler {
        val places = ArrayList<Place>()
        val how = ArrayList<Settlement>()

        override fun settle(
            place: Place,
            how: Settlement,
        ): Settle {
            places.add(place)
            this.how.add(how)
            return Settle.Settled
        }
    }

    private class Rig(
        factory: MqttStoreEngineFactory,
    ) {
        val settled = Settled()
        val inputs = LiveBuffers()
        val engine: MqttStoreEngine = factory.open(settled)

        fun segments(text: String): ByteSegments {
            val buffer = inputs.allocate(text.length.bytes)
            buffer.write(text.toReadBuffer())
            buffer.resetForRead()
            return byteSegmentsOfChunk(buffer)
        }

        /** One append as the lane does it: on [Append.Full] the pass ends (stop reading, group commit), the refused bytes are ours to close, and it goes again. */
        fun append(
            session: SessionKey,
            kind: RecordKind,
            text: String,
            place: Long,
        ) {
            while (tryAppend(session, kind, text, place) is Append.Full) engine.endOfPass()
        }

        /** One append, answered as the engine answers; a refused one is closed here, as the lane would. */
        fun tryAppend(
            session: SessionKey,
            kind: RecordKind,
            text: String,
            place: Long,
        ): Append {
            val bytes = segments(text)
            val answer = engine.append(session, kind, bytes, Place(place))
            if (answer is Append.Full) bytes.close()
            return answer
        }
    }

    private fun text(bytes: ReadBuffer): String = bytes.readText(bytes.remaining())

    private suspend fun replayed(
        engine: MqttStoreEngine,
        session: SessionKey,
    ): List<Pair<RecordKind, String>> {
        val seen = ArrayList<Pair<RecordKind, String>>()
        engine.recover(session) { seen.add(kind to text(bytes)) }
        return seen
    }

    @Test
    fun everyTakenAppendIsSettledDoneOnceInAppendOrderByTheEndOfThePass() {
        val rig = Rig(factory)
        for (i in 1L..3L) rig.append(alice, RecordKind.InboundPublish, "m$i", i)
        rig.engine.endOfPass()
        assertEquals(listOf(1L, 2L, 3L), rig.settled.places.map { it.raw }, "places settled, in append order")
        assertTrue(rig.settled.how.all { it == Settlement.Done }, "every place settles Done, never Abandoned")
    }

    @Test
    fun aPlaceIsSettledExactlyOnce() {
        val rig = Rig(factory)
        rig.append(alice, RecordKind.InboundPublish, "m", 1)
        rig.engine.endOfPass()
        rig.engine.endOfPass()
        rig.engine.endOfPass()
        assertEquals(listOf(1L), rig.settled.places.map { it.raw }, "later passes settle nothing again")
    }

    @Test
    fun anEmptyPassSettlesNothing() {
        val rig = Rig(factory)
        rig.engine.endOfPass()
        assertTrue(rig.settled.places.isEmpty())
    }

    @Test
    fun theEngineClosesTheBytesItTookOver() {
        val rig = Rig(factory)
        for (i in 1L..4L) rig.append(alice, RecordKind.OutboundPublish, "payload $i", i)
        rig.engine.endOfPass()
        rig.inputs.assertNoneLive()
    }

    @Test
    fun recoverReplaysASessionsRecordsInAppendOrderAndNothingOfAnother() =
        runTest {
            val rig = Rig(factory)
            rig.append(alice, RecordKind.Subscription, "a/#", 1)
            rig.append(bob, RecordKind.InboundPublish, "for bob", 2)
            rig.append(alice, RecordKind.InboundPublish, "one", 3)
            rig.append(alice, RecordKind.Released, "two", 4)
            rig.engine.endOfPass()
            assertEquals(
                listOf(RecordKind.Subscription to "a/#", RecordKind.InboundPublish to "one", RecordKind.Released to "two"),
                replayed(rig.engine, alice),
            )
            assertEquals(listOf(RecordKind.InboundPublish to "for bob"), replayed(rig.engine, bob))
        }

    @Test
    fun recoverCountsWhatItReplayedAndSaysWhenThereIsNothing() =
        runTest {
            val rig = Rig(factory)
            val stranger = SessionKey(BrokerEndpoint("other.test:1883"), ClientId("alice"))
            rig.append(alice, RecordKind.Handled, "x", 1)
            rig.append(alice, RecordKind.Acked, "y", 2)
            rig.engine.endOfPass()
            val replayed = rig.engine.recover(alice) {}
            assertEquals(2, assertIs<Recovered.Replayed>(replayed).count)
            assertIs<Recovered.NothingStored>(rig.engine.recover(stranger) {}, "the same client id on another broker is another session")
        }

    @Test
    fun everyKindRoundTrips() =
        runTest {
            val rig = Rig(factory)
            val kinds =
                listOf(
                    RecordKind.InboundPublish,
                    RecordKind.Released,
                    RecordKind.Handled,
                    RecordKind.OutboundPublish,
                    RecordKind.Acked,
                    RecordKind.Subscription,
                    RecordKind.Unsubscribed,
                )
            kinds.forEachIndexed { i, kind -> rig.append(alice, kind, "k$i", i + 1L) }
            rig.engine.endOfPass()
            assertEquals(kinds.mapIndexed { i, kind -> kind to "k$i" }, replayed(rig.engine, alice))
        }

    @Test
    fun fullTakesNothingAndSettlesNothing() {
        val rig = Rig(factory)
        var full = -1L
        for (i in 1L..LIMIT) {
            val answer = rig.tryAppend(alice, RecordKind.InboundPublish, "m", i)
            if (answer is Append.Full) {
                full = i
                break
            }
        }
        rig.engine.endOfPass()
        if (full < 0) {
            // An engine that never pushes back settles them all.
            assertEquals(LIMIT.toInt(), rig.settled.places.size)
            return
        }
        assertTrue(rig.settled.places.none { it.raw >= full }, "a place answered Full is not settled")
        assertEquals((1 until full).toList(), rig.settled.places.map { it.raw }, "every place taken before Full is settled")
        rig.inputs.assertNoneLive()
    }

    private companion object {
        const val LIMIT = 4096L
    }
}
