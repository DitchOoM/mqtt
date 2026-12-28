@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.sansio.Settlement

/** Makes empty media for the suite, one for each run. */
@MqttEngineApi
fun interface StoreMediumFactory {
    fun fresh(room: Room): StoreMedium

    /** How much a medium holds. */
    enum class Room {
        /** More than any test stores. */
        Ample,

        /** The store is full after some of the suite's small messages: at least 4, at most 4096. */
        Small,
    }
}

/** What outlives the process a store runs in (a disk, a database, a piece of memory), and the storage calls it sees. */
@MqttEngineApi
interface StoreMedium {
    /** What of a store is still there after the crash this medium plays. */
    val survives: Survives

    /** How many group commits reached the storage: syncs, transactions. */
    val commits: Int

    /**
     * A new process starts, and the one before is dead: its locks are gone, and nothing of it touches the medium any more. Before the
     * smallest thing its store does to the storage (a write of one byte, a sync, a request), the medium asks [StoreFate.step].
     */
    fun restart(fate: StoreFate): MqttStoreEngineFactory

    /** Returns when the store has settled every pass that was ended. A store that settles inside `endOfPass` returns at once. */
    suspend fun idle()
}

/** What a crash leaves of what was appended. A beginning without holes, always. */
@MqttEngineApi
enum class Survives {
    /** Everything settled [Settlement.Done]: every engine when only the process dies, and one that flushes when the power goes. */
    EverythingSettled,

    /** Possibly less than what was settled: an engine that only keeps its writes in order, when the power goes. */
    ABeginning,
}

/** What happens to one process: nothing, its death at one step, or storage that fails from one step on. */
@MqttEngineApi
class StoreFate private constructor(
    private val plan: Plan,
) {
    private sealed interface Plan {
        object Lives : Plan

        class Dies(
            val at: Int,
        ) : Plan

        class StorageFails(
            val at: Int,
        ) : Plan
    }

    /** What the medium does with a storage step. */
    enum class Step {
        Do,

        /** Not done: the call fails, as the storage's own calls fail. */
        Fail,
    }

    /** Steps so far, the session's and the storage's. */
    internal var steps = 0
        private set

    internal var storageSteps = 0
        private set

    /**
     * The medium is about to do the next step to its storage.
     *
     * @throws ProcessDied when the process dies before it, and at every step after.
     */
    fun step(): Step {
        moment()
        storageSteps++
        return if (plan is Plan.StorageFails && storageSteps >= plan.at) Step.Fail else Step.Do
    }

    /** A moment between two storage steps, where the process can die too. */
    internal fun moment() {
        steps++
        if (plan is Plan.Dies && steps >= plan.at) throw ProcessDied()
    }

    internal companion object {
        fun lives() = StoreFate(Plan.Lives)

        fun dies(at: Int) = StoreFate(Plan.Dies(at))

        fun storageFails(at: Int) = StoreFate(Plan.StorageFails(at))
    }
}

/** The process is dead. Not an [Exception], so that an engine that handles its storage's failures does not handle this one. */
@MqttEngineApi
class ProcessDied internal constructor() : Error("the process died here, as the test planned")
