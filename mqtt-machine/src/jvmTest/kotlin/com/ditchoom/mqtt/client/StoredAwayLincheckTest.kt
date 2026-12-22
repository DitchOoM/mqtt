@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.From
import com.ditchoom.mqtt.connection.Inbound
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.Keeping
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.PacketCopy
import com.ditchoom.mqtt.connection.Reception
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoreAnswers
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A message whose handler runs is stored away: the handler settles it from its own thread while the lane hears that it is stored. In every
 * order it is acknowledged once, and its entry is over once the handler is done: a settle that found neither the place nor the entry
 * would leave the entry in the store, and the message would be handled again after a restart.
 */
internal class StoredAwayModel {
    /** Takes everything; answers when the lane asks. */
    private class Shelf : MqttStoreEngine {
        val open = HashSet<Long>()
        val places = ArrayList<Place>()
        override val state: StoreState get() = StoreState.Working
        override val fill: StoreFill.Of get() = nothing
        private val nothing = StoreFill.Of(0, 0, StoreBounds.Unbounded)

        override fun append(
            session: SessionKey,
            entry: EntryNumber,
            kind: EntryKind,
            bytes: ByteSegments,
            at: StoredAt,
            done: Place,
        ): Append {
            open += entry.raw
            places += done
            return Append.Taken
        }

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted {
            if (note == EntryNote.Over) open -= entry.raw
            places += done
            return Noted.Taken
        }

        override fun forget(
            session: SessionKey,
            done: Place,
        ): Noted = Noted.Taken

        override fun endOfPass() = Unit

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

    private object Handler : Inbound {
        override fun atMostOnce(
            kept: ByteSegments,
            topic: InboundTopic,
            carries: CarriedIds,
        ) = Unit

        override fun ordered(
            seq: Seq,
            kept: ByteSegments,
            topic: InboundTopic,
            carries: CarriedIds,
            from: From,
        ) = Reception.Taken

        override fun packetOf(seq: Seq): PacketCopy =
            PacketCopy.Of(byteSegmentsOfChunk(V311.publish(Delivery.AtMostOnce, "t", "m") as PlatformBuffer))

        override fun connected(resumed: Boolean) = Unit

        override fun linkEnded() = Unit
    }

    private val shelf = Shelf()
    private val records = Records.In(shelf, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("model"), StoredSession.Empty)
    private val machines =
        MqttMachines(
            V311.wire(0, SessionStart.Resume, 4),
            Limits.Default.withMaxInFlightOps(4),
            Handler,
            15.seconds,
            5.seconds,
            memory = BufferFactory.managed(),
            records = records,
        )
    private val ledger = (machines.keeping as Keeping.InStore).ledger
    private val first: Seq
    private var isSettling = false

    @Volatile private var hasSettled = false

    init {
        val session = Session(machines, Limits.Default, Reconnect.Never)
        machines.machine(session, LinkAttempt.First)
        val places =
            (1..4).map { id ->
                val packet = V311.publish(Delivery.atLeastOnce(PacketId.of(id)), "t", "m") as PlatformBuffer
                machines.places.reserve(id or (QoS.AtLeastOnce.level shl 16), Nanos(0), { error("full") }) { seq ->
                    ledger.received.arrived(seq, id, 1, byteSegmentsOfChunk(packet), InboundTopic.InFrame, CarriedIds.NONE)
                    seq
                }
            }
        first = places.first()
        ledger.received.relieve()
    }

    /** The handler of the first message finishes, once. */
    @Operation(nonParallelGroup = "handler")
    fun settle(): String {
        if (isSettling) return "over"
        isSettling = true
        return machines.places
            .settle(first, Settlement.Done)
            .toString()
            .also { hasSettled = true }
    }

    /** The store answers, and the lane's pass hears it. */
    @Operation(nonParallelGroup = "lane")
    fun pass(): Int {
        for (place in shelf.places) records.settle(place, Settlement.Done)
        shelf.places.clear()
        ledger.pass(StoreAnswers.NoLink)
        return machines.places.ring.retire { payload, how ->
            machines.places.retired((payload and 0xFFFF).toInt(), how)
        }
    }

    /** What is left once the handler is done and everything was said. */
    @Operation(nonParallelGroup = "lane")
    fun left(): Int {
        if (!hasSettled) return -1
        repeat(3) { pass() }
        return shelf.open.size
    }
}

class StoredAwayLincheckTest {
    @Test
    fun aHandlerThatEndsWhileItsMessageIsStoredAwayIsNeverLost() =
        ModelCheckingOptions()
            .iterations(5)
            .invocationsPerIteration(500)
            .threads(2)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(1)
            .addCustomScenario {
                parallel {
                    thread { actor(StoredAwayModel::settle) }
                    thread { actor(StoredAwayModel::pass) }
                }
                post { actor(StoredAwayModel::left) }
            }.check(StoredAwayModel::class.java)
}
