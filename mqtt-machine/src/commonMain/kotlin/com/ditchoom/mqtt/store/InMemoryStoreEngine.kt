@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.sansio.Settlement

/**
 * Keeps records for the life of the process, in [memory]. The group commit is a move from the pass's pending list to the
 * settled list; [Append.Full] answers when a pass holds [maxPerPass] records. Lane-confined, like the loop that appends.
 */
@MqttEngineApi
class InMemoryStoreEngine(
    private val settler: PlaceSettler,
    private val memory: BufferFactory,
    private val maxPerPass: Int = Int.MAX_VALUE,
) : MqttStoreEngine {
    private class Held(
        val session: SessionKey,
        val kind: RecordKind,
        val copy: PlatformBuffer,
        val place: Place,
    )

    private val pending = ArrayList<Held>()
    private val settled = ArrayList<Held>()

    override fun append(
        session: SessionKey,
        record: RecordKind,
        bytes: ByteSegments,
        done: Place,
    ): Append {
        if (pending.size >= maxPerPass) return Append.Full
        val copy = memory.allocate(bytes.size)
        bytes.forEachRun { copy.write(it) }
        copy.resetForRead()
        bytes.close()
        pending.add(Held(session, record, copy, done))
        return Append.Taken
    }

    override fun endOfPass() {
        for (held in pending) {
            settled.add(held)
            settler.settle(held.place, Settlement.Done)
        }
        pending.clear()
    }

    override suspend fun recover(
        session: SessionKey,
        each: RecoveredRecord.() -> Unit,
    ): Recovered {
        var count = 0
        for (held in settled) {
            if (held.session != session) continue
            RecoveredRecord(held.kind, held.copy.slice()).each()
            count++
        }
        return if (count == 0) Recovered.NothingStored else Recovered.Replayed(count)
    }
}
