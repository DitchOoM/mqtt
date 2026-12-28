@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNotOver
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlin.test.fail

/** One thing a session writes, as a test says it. */
internal sealed interface Write {
    val session: SessionKey

    data class Opens(
        override val session: SessionKey,
        val entry: Long,
        val kind: EntryKind,
        val text: String,
    ) : Write

    data class Notes(
        override val session: SessionKey,
        val entry: Long,
        val note: EntryNote,
    ) : Write

    data class Forgets(
        override val session: SessionKey,
    ) : Write
}

/** [replayOf] looks at the writes of one session only, so the number names the entry. */
private fun Write.isOf(entry: Long): Boolean =
    when (this) {
        is Write.Opens -> this.entry == entry
        is Write.Notes -> this.entry == entry
        is Write.Forgets -> false
    }

/** What the store must replay for [session] when it holds [writes]: the contract's rule for ended entries, written down once. */
internal fun replayOf(
    writes: List<Write>,
    session: SessionKey,
): List<Write> {
    val held = ArrayList<Write>()
    for (w in writes) {
        if (w.session != session) continue
        when (w) {
            is Write.Opens -> held += w
            is Write.Notes ->
                when {
                    held.none { it is Write.Opens && it.entry == w.entry } -> Unit
                    w.note == EntryNote.Over -> held.removeAll { it.isOf(w.entry) }
                    else -> held += w
                }
            is Write.Forgets -> held.clear()
        }
    }
    return held
}

/** The owner of one open store, as a session's lane drives it, and what the store told it. */
internal class StoreRun private constructor(
    private val medium: StoreMedium,
    private val fate: StoreFate,
) {
    lateinit var engine: MqttStoreEngine
        private set

    /** Everything the engine took, in order; the place of each is its index. A write under way when the process died is the last one. */
    val taken = ArrayList<Write>()

    /** What the engine settled, in the order it did. */
    val settled = ArrayList<Pair<Long, Settlement>>()

    /** Passes that ended with something appended. */
    var passes = 0
        private set
    private var inPass = 0

    val inputs = LiveBuffers()

    var onSettled: (Long, Settlement) -> Unit = { _, _ -> }

    private val settler =
        PlaceSettler { place, how ->
            fate.moment()
            settled += place.raw to how
            // Bytes the engine still holds are of entries it has not settled: a caller may use its memory again from here on.
            val unsettled = taken.drop(settled.size).count { it is Write.Opens }
            if (inputs.live > unsettled) fail("place ${place.raw} is settled, and ${inputs.live} entries' bytes are open, not $unsettled")
            onSettled(place.raw, how)
            Settle.Settled
        }

    val done: Int get() = settled.count { it.second == Settlement.Done }

    /** One write, answered as the engine does. Bytes it refused are closed here, as the lane would. */
    fun tryWrite(write: Write): Append {
        fate.moment()
        val place = Place(taken.size.toLong())
        taken += write
        val answer =
            when (write) {
                is Write.Opens -> {
                    val bytes = segments(write.text)
                    val answer =
                        try {
                            engine.append(write.session, EntryNumber(write.entry), write.kind, bytes, atOf(write.entry), place)
                        } catch (notOver: EntryNotOver) {
                            taken.removeAt(taken.lastIndex)
                            bytes.close()
                            throw notOver
                        }
                    if (answer !is Append.Taken) bytes.close()
                    answer
                }
                is Write.Notes -> engine.note(write.session, EntryNumber(write.entry), write.note, place).asAppend()
                is Write.Forgets -> engine.forget(write.session, place).asAppend()
            }
        if (answer is Append.Taken) inPass++ else taken.removeAt(taken.lastIndex)
        return answer
    }

    private fun Noted.asAppend(): Append =
        when (this) {
            Noted.Taken -> Append.Taken
            Noted.PassFull -> Append.PassFull
            is Noted.Stopped -> Append.Stopped(why)
        }

    /** One write as the lane does it: a full pass ends, and the write goes into the next one. Answers its place. */
    fun write(write: Write): Long {
        val answer = tryWrite(write).let { if (it is Append.PassFull) endOfPass().let { _ -> tryWrite(write) } else it }
        if (answer !is Append.Taken) fail("$write was answered $answer; settled so far: $settled")
        return taken.lastIndex.toLong()
    }

    fun endOfPass() {
        fate.moment()
        if (inPass > 0) passes++
        inPass = 0
        engine.endOfPass()
    }

    suspend fun commit() {
        endOfPass()
        medium.idle()
    }

    private fun segments(text: String): ByteSegments {
        val buffer = inputs.allocate(text.length.bytes)
        buffer.write(text.toReadBuffer())
        buffer.resetForRead()
        return byteSegmentsOfChunk(buffer)
    }

    companion object {
        /** When entry [number] was stored, on the wall clock. */
        fun atOf(number: Long) = StoredAt(1_700_000_000_000 + number)

        suspend fun open(
            medium: StoreMedium,
            fate: StoreFate = StoreFate.lives(),
        ): StoreRun =
            when (val opening = opening(medium, fate)) {
                is Opening.Opened -> opening.run
                is Opening.Refused -> fail("a store nobody holds was refused: ${opening.why}")
            }

        suspend fun opening(
            medium: StoreMedium,
            fate: StoreFate,
        ): Opening {
            val run = StoreRun(medium, fate)
            return when (val opening = medium.restart(fate).open(run.settler)) {
                is StoreOpening.Opened -> {
                    run.engine = opening.engine
                    Opening.Opened(run)
                }
                is StoreOpening.Refused -> Opening.Refused(opening.why)
            }
        }
    }

    sealed interface Opening {
        class Opened(
            val run: StoreRun,
        ) : Opening

        class Refused(
            val why: StoreFailure.AtOpen,
        ) : Opening
    }
}

/** What [MqttStoreEngine.recover] and [MqttStoreEngine.read] give for [session], as the writes that made it. */
internal suspend fun MqttStoreEngine.replayed(session: SessionKey): List<Write> {
    val records = ArrayList<StoredRecord>()
    when (val end = recover(session) { records += it }) {
        is Recovered.NothingStored -> if (records.isNotEmpty()) fail("NothingStored, after ${records.size} records")
        is Recovered.Replayed -> if (records.size != end.records) fail("Replayed(${end.records}), after ${records.size} records")
        is Recovered.Failed -> fail("the store could not be read: ${end.why}")
    }
    return records.map { record ->
        when (record) {
            is StoredRecord.Noted -> Write.Notes(session, record.entry.raw, record.note)
            is StoredRecord.Opened -> {
                val text = text(session, record.entry)
                if (record.size != text.length.toLong()) fail("entry ${record.entry.raw} has size ${record.size}, its bytes are '$text'")
                if (record.at != StoreRun.atOf(record.entry.raw)) fail("entry ${record.entry.raw} was stored at ${record.at}")
                Write.Opens(session, record.entry.raw, record.kind, text)
            }
        }
    }
}

internal suspend fun MqttStoreEngine.text(
    session: SessionKey,
    entry: EntryNumber,
): String =
    when (val read = read(session, entry) { it.readText(it.remaining()) }) {
        is StoreRead.Read -> read.value
        StoreRead.Gone -> fail("entry ${entry.raw} was replayed, and its bytes are gone")
        is StoreRead.Failed -> fail("entry ${entry.raw} could not be read: ${read.why}")
    }
