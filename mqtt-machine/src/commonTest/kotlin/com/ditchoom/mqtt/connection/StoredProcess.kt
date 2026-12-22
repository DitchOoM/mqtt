@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MqttStoreStopped
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlin.test.assertIs
import kotlin.test.fail

internal val STORE_KEY = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("rig"))

/** Works for the next [left] records, then fails. */
internal class FailingMemory(
    var left: Int,
) : BufferFactory by BufferFactory.managed() {
    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer =
        if (left-- <=
            0
        ) {
            throw IllegalStateException("the file is gone")
        } else {
            BufferFactory.managed().allocate(size, byteOrder)
        }
}

/** One run of the program over a store whose storage answers when the test says so. */
internal class Process<C : Any> private constructor(
    proto: Proto<C>,
    val engine: MqttStoreEngine,
    private val waiting: ArrayDeque<Pair<Place, Settlement>>,
    stored: StoredSession,
    window: Int,
    limits: Limits,
) {
    var commits = 0
    val facts = ArrayList<Fact>()
    val told: List<MqttStoreStopped> get() = facts.filterIsInstance<MqttStoreStopped>()

    /** What was given to the store, by kind or note, in order; the session's own record left out. */
    val writes = ArrayList<String>()
    private val counted =
        object : MqttStoreEngine by engine {
            override fun append(
                session: SessionKey,
                entry: EntryNumber,
                kind: EntryKind,
                bytes: ByteSegments,
                at: StoredAt,
                done: Place,
            ) = engine.append(session, entry, kind, bytes, at, done).also {
                if (it is Append.Taken &&
                    kind != EntryKind.Session
                ) {
                    writes += "$kind".substringBefore("(")
                }
            }

            override fun note(
                session: SessionKey,
                entry: EntryNumber,
                note: EntryNote,
                done: Place,
            ) = engine.note(session, entry, note, done).also { writes += "$note" }

            override fun endOfPass() {
                val before = waiting.size
                engine.endOfPass()
                if (waiting.size > before) commits++
            }
        }
    private val watch = Watch.of(Observer { if (it is Fact) facts += it }, DrainStart { it.drain() })
    private val records = Records.In(counted, STORE_KEY, { StoredAt(0) }, watch, Where.Session("rig"), stored)
    val rig = Rig(proto, window = window, limits = limits, records = records)

    /** One pass of the lane, with the group commit at its end that a session does when it runs. */
    fun pass() {
        if (rig.hasLink) rig.link.flush()
        val _ = rig.machines.store.endOfPass(rig.clock.now())
    }

    /** The storage answers for everything committed so far; the lane hears of it in its next pass. */
    fun storeAnswers() {
        while (waiting.isNotEmpty()) {
            val (place, how) = waiting.removeFirst()
            val _ = records.settle(place, how)
        }
        pass()
    }

    /** The store answers until it has nothing more to say. */
    fun settle() {
        pass()
        while (waiting.isNotEmpty()) storeAnswers()
    }

    fun feed(bytes: com.ditchoom.buffer.ReadBuffer) {
        rig.link.feed(bytes)
        pass()
    }

    /** Places a message without a pass of the lane. */
    fun place(
        qos: QoS,
        payload: String,
    ): RecPublish {
        val op = RecPublish(rig.machines, rig.proto.publishBody("t/a", payload, qos), qos)
        rig.session.reserve(op, { fail("full") }, { fail("ended: $it") }) { seq ->
            op.placed(rig.session, seq)
            rig.session.submit(seq)
        }
        return op
    }

    /** Places a message, and the pass that takes it in. */
    fun publish(
        qos: QoS,
        payload: String = "p",
    ): RecPublish = place(qos, payload).also { pass() }

    companion object {
        suspend fun <C : Any> open(
            proto: Proto<C>,
            records: InMemoryRecords = InMemoryRecords(),
            memory: BufferFactory = BufferFactory.managed(),
            bounds: StoreBounds = StoreBounds.Unbounded,
            maxPerPass: Int = Int.MAX_VALUE,
            window: Int = 16,
            limits: Limits = Limits.Default,
        ): Process<C> {
            val waiting = ArrayDeque<Pair<Place, Settlement>>()
            val settler =
                PlaceSettler { place, how ->
                    waiting.addLast(place to how)
                    Settle.Settled
                }
            val opening = InMemoryStore(memory, bounds, maxPerPass, records).open(settler)
            val engine = assertIs<StoreOpening.Opened>(opening).engine
            return Process(proto, engine, waiting, engine.session(), window, limits)
        }
    }
}

internal suspend fun MqttStoreEngine.session(memory: BufferFactory = BufferFactory.managed()): StoredSession =
    assertIs<StoredSession.Reading.Read>(StoredSession.read(this, STORE_KEY, memory)).session

/** The messages stored, in order. */
internal suspend fun MqttStoreEngine.packets(): List<String> = stored { it is EntryKind.OutboundPublish || it == EntryKind.InboundPublish }

/** Everything stored, in order. */
internal suspend fun MqttStoreEngine.stored(which: (EntryKind) -> Boolean = { true }): List<String> {
    val entries = ArrayList<EntryNumber>()
    val _ = recover(STORE_KEY) { if (it is StoredRecord.Opened && which(it.kind)) entries += it.entry }
    return entries.map { assertIs<StoreRead.Read<String>>(read(STORE_KEY, it) { bytes -> bytes.hex() }).value }
}

/** Every note stored, with the number of the entry it belongs to. */
internal suspend fun MqttStoreEngine.notes(): List<String> {
    val notes = ArrayList<String>()
    val _ = recover(STORE_KEY) { if (it is StoredRecord.Noted) notes += "${it.entry.raw} ${it.note}" }
    return notes
}
