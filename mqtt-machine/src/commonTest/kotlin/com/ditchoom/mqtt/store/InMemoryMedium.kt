@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.testkit.contract.StoreFate
import com.ditchoom.mqtt.testkit.contract.StoreMedium
import com.ditchoom.mqtt.testkit.contract.StoreMediumFactory
import com.ditchoom.mqtt.testkit.contract.StoreMediumFactory.Room
import com.ditchoom.mqtt.testkit.contract.Survives
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.testkit.LiveBuffers

/** What stands between the suite and the engine: nothing, or one defect. */
internal fun interface Around {
    suspend fun open(
        settler: PlaceSettler,
        store: MqttStoreEngineFactory,
    ): StoreOpening

    companion object {
        val Nothing = Around { settler, store -> store.open(settler) }

        /** [change] over the engine, whose places are settled through [settling]. */
        fun engine(
            settling: (PlaceSettler) -> PlaceSettler = { it },
            change: (MqttStoreEngine, PlaceSettler) -> MqttStoreEngine,
        ) = Around { settler, store ->
            when (val opening = store.open(settling(settler))) {
                is StoreOpening.Opened -> StoreOpening.Opened(change(opening.engine, settler), opening.tail)
                is StoreOpening.Refused -> opening
            }
        }
    }
}

/**
 * The in-memory store's medium: the records outlive the store that is opened on them, as if its process had died. A storage step is
 * the memory an entry's bytes take; the suite itself cuts between the commits of one pass, where their places are settled.
 */
internal class InMemoryMedium(
    private val bounds: StoreBounds,
    private val maxPerPass: Int = Int.MAX_VALUE,
    private val settles: Settles = Settles.InThePass,
    private val around: Around = Around.Nothing,
    override val survives: Survives = Survives.EverythingSettled,
) : StoreMedium {
    /** When the suite hears of a settled place. */
    enum class Settles {
        InThePass,

        /** As a store that writes on another thread: after the pass, when the storage has answered. */
        Later,
    }

    val memory = LiveBuffers()
    private val records = InMemoryRecords()
    private var storage = Answers { _, _ -> com.ditchoom.sansio.Settle.Settled }

    override var commits = 0
        private set

    override fun restart(fate: StoreFate): MqttStoreEngineFactory {
        val store = InMemoryStore(Failing(memory, fate), bounds, maxPerPass, records)
        return MqttStoreEngineFactory { settler ->
            val answers = Answers(settler)
            when (val opening = around.open(answers, store)) {
                is StoreOpening.Opened -> {
                    storage = answers
                    StoreOpening.Opened(Counted(opening.engine, answers), opening.tail)
                }
                is StoreOpening.Refused -> opening
            }
        }
    }

    override suspend fun idle() = storage.answer()

    private inner class Answers(
        private val settler: PlaceSettler,
    ) : PlaceSettler {
        private val waiting = ArrayDeque<Pair<Place, Settlement>>()

        /** A commit is what settles places: all of one [MqttStoreEngine.endOfPass] together, and each one settled outside of it. */
        var inCommit = false
        var settledInCommit = 0

        override fun settle(
            place: Place,
            how: Settlement,
        ): com.ditchoom.sansio.Settle {
            if (inCommit) settledInCommit++ else commits++
            if (settles == Settles.InThePass) return settler.settle(place, how)
            waiting.addLast(place to how)
            return com.ditchoom.sansio.Settle.Settled
        }

        fun answer() {
            while (waiting.isNotEmpty()) {
                val (place, how) = waiting.removeFirst()
                settler.settle(place, how)
            }
        }
    }

    private inner class Counted(
        private val engine: MqttStoreEngine,
        private val answers: Answers,
    ) : MqttStoreEngine by engine {
        override fun endOfPass() {
            answers.inCommit = true
            answers.settledInCommit = 0
            engine.endOfPass()
            answers.inCommit = false
            if (answers.settledInCommit > 0) commits++
        }

        override suspend fun close() {
            engine.close()
            answers.answer()
        }
    }

    private class Failing(
        private val memory: BufferFactory,
        private val fate: StoreFate,
    ) : BufferFactory by memory {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer =
            when (fate.step()) {
                StoreFate.Step.Do -> memory.allocate(size, byteOrder)
                StoreFate.Step.Fail -> throw NoMemory()
            }
    }

    private class NoMemory : RuntimeException("no memory, as the test planned")

    companion object {
        fun of(
            maxPerPass: Int = Int.MAX_VALUE,
            small: StoreBounds = StoreBounds(entries = 7, bytes = Long.MAX_VALUE),
            settles: Settles = Settles.InThePass,
            around: Around = Around.Nothing,
            survives: Survives = Survives.EverythingSettled,
        ) = StoreMediumFactory { room ->
            val bounds =
                when (room) {
                    Room.Ample -> StoreBounds.Unbounded
                    Room.Small -> small
                }
            InMemoryMedium(bounds, maxPerPass, settles, around, survives)
        }
    }
}
