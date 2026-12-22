@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MqttStoreStopped
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell

/** Where a PUBLISH's record is. */
internal sealed interface Recording {
    /** It has none: QoS 0, or a session that keeps nothing. */
    data object None : Recording

    /** The store has it and did not answer yet. The PUBLISH waits. */
    data object Pending : Recording

    /** As durable as the store promises. */
    data object Stored : Recording

    /** The store does not keep it. */
    class Refused(
        val why: Append.Refused,
    ) : Recording
}

/** What the machines store before they send. Lane only. */
internal sealed interface Records {
    fun record(
        op: PublishOp,
        session: Session,
        memory: BufferFactory,
    ): Recording

    /** The store settled a record as [how]. */
    fun recorded(how: Settlement): Recording

    fun endOfPass()

    /** The session keeps nothing beyond the process. */
    object None : Records {
        override fun record(
            op: PublishOp,
            session: Session,
            memory: BufferFactory,
        ): Recording = Recording.None

        override fun recorded(how: Settlement): Recording = Recording.None

        override fun endOfPass() = Unit
    }

    /** Everything goes to [engine], under [key]. The engine's settler is [Session.stored]. */
    class In(
        private val engine: MqttStoreEngine,
        private val key: SessionKey,
        private val now: () -> StoredAt,
        private val watch: Watch,
        private val where: Where,
        /** The greatest number among the entries the store held for [key] when it was opened; 0 when it held none. */
        private var lastEntry: Long,
    ) : Records {
        private enum class Told { NotYet, Once }

        private var stop = Told.NotYet

        override fun record(
            op: PublishOp,
            session: Session,
            memory: BufferFactory,
        ): Recording {
            val bytes = encoded(op, memory)
            val entry = EntryNumber(++lastEntry)
            val place = Place(session.storing(op.seq).raw)
            val answer = append(entry, bytes, place)
            if (answer !is Append.PassFull) return recording(answer, bytes)
            engine.endOfPass()
            return recording(append(entry, bytes, place), bytes)
        }

        private fun append(
            entry: EntryNumber,
            bytes: ByteSegments,
            place: Place,
        ): Append = engine.append(key, entry, EntryKind.OutboundPublish, bytes, now(), place)

        private fun recording(
            answer: Append,
            bytes: ByteSegments,
        ): Recording {
            if (answer !is Append.Taken) bytes.close()
            return when (answer) {
                Append.Taken -> Recording.Pending
                Append.PassFull -> stopped(StoreFailure.StorageFailed(StoreBrokeItsContract("a new pass had no room")))
                is Append.StoreFull -> Recording.Refused(answer)
                is Append.Stopped -> stopped(answer.why)
            }
        }

        override fun recorded(how: Settlement): Recording {
            if (how == Settlement.Done) return Recording.Stored
            return when (val state = engine.state) {
                is StoreState.Stopped -> stopped(state.why)
                StoreState.Working -> stopped(StoreFailure.StorageFailed(StoreBrokeItsContract("it abandoned a record and works on")))
            }
        }

        private fun stopped(why: StoreFailure.AtWork): Recording {
            if (stop == Told.NotYet) {
                stop = Told.Once
                watch.tell { MqttStoreStopped(why, where) }
            }
            return Recording.Refused(Append.Stopped(why))
        }

        override fun endOfPass() = engine.endOfPass()

        private fun encoded(
            op: PublishOp,
            memory: BufferFactory,
        ): ByteSegments {
            val packet = memory.allocate(op.body.size.bytes)
            op.body.write(packet, op.delivery(redelivery = false))
            packet.resetForRead()
            return byteSegmentsOfChunk(packet)
        }
    }
}

/** An engine did what [MqttStoreEngine] rules out. */
internal class StoreBrokeItsContract(
    override val message: String,
) : IllegalStateException()
