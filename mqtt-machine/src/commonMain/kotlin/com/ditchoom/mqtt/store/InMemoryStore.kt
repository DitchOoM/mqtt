@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Settlement
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

/** How much a store in memory may hold: messages and subscriptions, and their bytes. */
class StoreBounds(
    val entries: Long,
    val bytes: Long,
) {
    companion object {
        val Unbounded: StoreBounds = StoreBounds(Long.MAX_VALUE, Long.MAX_VALUE)

        /** As many bytes as a client may hold of received messages by default ([Limits.maxHeldBytes]: 64 MiB), however many entries. */
        val Default: StoreBounds = StoreBounds(Long.MAX_VALUE, Limits.Default.maxHeldBytes.inWholeBytes)

        internal fun text(bound: Long): String = if (bound == Long.MAX_VALUE) "any number of" else "$bound"
    }
}

/**
 * A store in [memory]: what it holds outlives the owner that opened it, not the process. The group commit moves the records of the
 * pass to the ones that count.
 */
@MqttEngineApi
class InMemoryStore internal constructor(
    private val memory: BufferFactory,
    private val bounds: StoreBounds,
    private val maxPerPass: Int,
    private val records: InMemoryRecords,
) : MqttStoreEngineFactory {
    constructor(
        memory: BufferFactory,
        bounds: StoreBounds = StoreBounds.Unbounded,
        maxPerPass: Int = Int.MAX_VALUE,
    ) : this(memory, bounds, maxPerPass, InMemoryRecords())

    private val owners = AtomicInt(0)

    override suspend fun open(settler: PlaceSettler): StoreOpening {
        if (!owners.compareAndSet(0, 1)) return StoreOpening.Refused(StoreFailure.InUse)
        val engine = InMemoryEngine(settler, memory, bounds, maxPerPass, records) { owners.store(0) }
        return StoreOpening.Opened(engine, StoreTail.Clean)
    }
}

/** What an [InMemoryStore] holds: per session its records in append order. */
internal class InMemoryRecords {
    class Entry(
        val bytes: PlatformBuffer,
        val size: Long,
        val kind: EntryKind,
    ) {
        /** Where its records are in [Session.records]. */
        val at = ArrayList<Long>(4)
    }

    class Session {
        val entries = HashMap<EntryNumber, Entry>()
        val records = LinkedHashMap<Long, StoredRecord>()
    }

    private val sessions = HashMap<SessionKey, Session>()
    private var next = 0L

    fun of(session: SessionKey): Session = sessions.getOrPut(session) { Session() }

    inline fun <R> find(
        session: SessionKey,
        none: () -> R,
        found: (Session) -> R,
    ): R {
        val held = sessions[session] ?: return none()
        return found(held)
    }

    fun add(
        to: Session,
        entry: Entry,
        record: StoredRecord,
    ) {
        entry.at += next
        to.records[next++] = record
    }

    /** Gives back [entry] and everything recorded of it, and tells [freed]. */
    fun drop(
        session: SessionKey,
        entry: EntryNumber,
        freed: (Entry) -> Unit,
    ) = find(session, { }) { held ->
        val over = held.entries.remove(entry)
        if (over != null) {
            for (at in over.at) held.records.remove(at)
            over.bytes.freeNativeMemory()
            freed(over)
        }
        if (held.entries.isEmpty()) sessions.remove(session)
    }

    fun drop(
        session: SessionKey,
        freed: (Entry) -> Unit,
    ) = find(session, { }) { held ->
        held.entries.keys
            .toList()
            .forEach { drop(session, it, freed) }
    }

    inline fun forEachEntry(each: (SessionKey, EntryNumber, Entry) -> Unit) {
        for ((session, held) in sessions) for ((number, entry) in held.entries) each(session, number, entry)
    }
}

private class InMemoryEngine(
    private val settler: PlaceSettler,
    private val memory: BufferFactory,
    private val bounds: StoreBounds,
    private val maxPerPass: Int,
    private val records: InMemoryRecords,
    private val letGo: () -> Unit,
) : MqttStoreEngine {
    private sealed interface Pending {
        val session: SessionKey
        val place: Place

        class Opens(
            override val session: SessionKey,
            override val place: Place,
            val record: StoredRecord.Opened,
            val bytes: PlatformBuffer,
        ) : Pending

        class Notes(
            override val session: SessionKey,
            override val place: Place,
            val record: StoredRecord.Noted,
        ) : Pending

        class Forgets(
            override val session: SessionKey,
            override val place: Place,
        ) : Pending
    }

    private val pending = ArrayDeque<Pending>()

    private data class Key(
        val session: SessionKey,
        val entry: EntryNumber,
    )

    // The entries that are not over once this pass is committed.
    private val open = HashSet<Key>()

    // What takes room: an entry gives it back when its end is committed. Written on the lane, read from any thread.
    private val entries = AtomicLong(0)
    private val bytes = AtomicLong(0)
    private val freed: (InMemoryRecords.Entry) -> Unit = {
        if (it.kind !is EntryKind.Small) takes(-1, -it.size)
    }

    private fun takes(
        entries: Long,
        bytes: Long,
    ) {
        this.entries.store(this.entries.load() + entries)
        this.bytes.store(this.bytes.load() + bytes)
    }

    override val fill: StoreFill.Of get() = StoreFill.Of(entries.load(), bytes.load(), bounds)

    init {
        records.forEachEntry { session, number, entry ->
            open += Key(session, number)
            if (entry.kind !is EntryKind.Small) takes(1, entry.size)
        }
    }

    @Volatile override var state: StoreState = StoreState.Working
        private set

    override fun append(
        session: SessionKey,
        entry: EntryNumber,
        kind: EntryKind,
        bytes: ByteSegments,
        at: StoredAt,
        done: Place,
    ): Append {
        whenStopped { return Append.Stopped(it) }
        if (Key(session, entry) in open) throw EntryNotOver(entry)
        if (pending.size >= maxPerPass) return Append.PassFull
        val size = bytes.size.inWholeBytes
        val takesRoom = kind !is EntryKind.Small
        val entries = entries.load()
        val held = this.bytes.load()
        if (takesRoom && entries >= bounds.entries) return Append.StoreFull(StoreLimit.Entries(bounds.entries, entries))
        if (takesRoom && size > bounds.bytes - held) return Append.StoreFull(StoreLimit.Bytes(bounds.bytes, held, size))
        val copy =
            try {
                copyOf(bytes)
            } catch (e: Exception) {
                val why = StoreFailure.StorageFailed(e)
                stop(why)
                return Append.Stopped(why)
            }
        bytes.close()
        pending.addLast(Pending.Opens(session, done, StoredRecord.Opened(entry, kind, at, size), copy))
        open += Key(session, entry)
        if (takesRoom) takes(1, size)
        return Append.Taken
    }

    private fun copyOf(bytes: ByteSegments): PlatformBuffer {
        val copy = memory.allocate(bytes.size)
        bytes.forEachRun { copy.write(it) }
        copy.resetForRead()
        return copy
    }

    override fun note(
        session: SessionKey,
        entry: EntryNumber,
        note: EntryNote,
        done: Place,
    ): Noted =
        take {
            if (note == EntryNote.Over) open -= Key(session, entry)
            Pending.Notes(session, done, StoredRecord.Noted(entry, note))
        }

    override fun forget(
        session: SessionKey,
        done: Place,
    ): Noted =
        take {
            open.removeAll { it.session == session }
            Pending.Forgets(session, done)
        }

    private inline fun take(make: () -> Pending): Noted {
        whenStopped { return Noted.Stopped(it) }
        if (pending.size >= maxPerPass) return Noted.PassFull
        pending.addLast(make())
        return Noted.Taken
    }

    override fun endOfPass() {
        while (pending.isNotEmpty()) {
            val record = pending.removeFirst()
            commit(record)
            settler.settle(record.place, Settlement.Done)
        }
    }

    private fun commit(record: Pending) {
        when (record) {
            is Pending.Opens -> {
                val held = records.of(record.session)
                val entry = InMemoryRecords.Entry(record.bytes, record.record.size, record.record.kind)
                held.entries[record.record.entry] = entry
                records.add(held, entry, record.record)
            }
            is Pending.Notes ->
                records.find(record.session, { }) { held ->
                    val entry = held.entries[record.record.entry]
                    when {
                        entry == null -> Unit
                        record.record.note == EntryNote.Over -> records.drop(record.session, record.record.entry, freed)
                        else -> records.add(held, entry, record.record)
                    }
                }
            is Pending.Forgets -> records.drop(record.session, freed)
        }
    }

    override suspend fun recover(
        session: SessionKey,
        each: (StoredRecord) -> Unit,
    ): Recovered =
        records.find(session, { Recovered.NothingStored }) { held ->
            held.records.values.forEach(each)
            Recovered.Replayed(held.records.size)
        }

    override suspend fun <R> read(
        session: SessionKey,
        entry: EntryNumber,
        block: (ReadBuffer) -> R,
    ): StoreRead<R> =
        records.find(session, { StoreRead.Gone }) { held ->
            val stored = held.entries[entry]
            if (stored == null) StoreRead.Gone else StoreRead.Read(block(stored.bytes.slice()))
        }

    override suspend fun close() {
        whenStopped { if (it == StoreFailure.Closed) return }
        endOfPass()
        state = StoreState.Stopped(StoreFailure.Closed)
        letGo()
    }

    private fun stop(why: StoreFailure.AtWork) {
        state = StoreState.Stopped(why)
        while (pending.isNotEmpty()) {
            val record = pending.removeFirst()
            if (record is Pending.Opens) record.bytes.freeNativeMemory()
            settler.settle(record.place, Settlement.Abandoned)
        }
    }

    private inline fun whenStopped(then: (StoreFailure.AtWork) -> Unit) {
        val now = state
        if (now is StoreState.Stopped) then(now.why)
    }
}
