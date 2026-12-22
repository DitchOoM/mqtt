package com.ditchoom.mqtt.client

import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test

/**
 * The chain of every operation made ([Made]): callers add to it while the lane retires some and clears them out of it, and another thread
 * reads it for the outgoing list. No operation in use is ever lost from it, for a reader at any moment or afterwards.
 */
internal class MadeModel {
    private class One : Listed {
        @Volatile override var olderMade: Listed? = null

        @Volatile override var isRetired: Retirement = Retirement.InUse
    }

    private val made = Made<One>()
    private val old = List(3) { One().also(made::add) }
    private val added = java.util.concurrent.ConcurrentLinkedQueue<One>()

    @Operation(nonParallelGroup = "caller")
    fun add() {
        val one = One()
        made.add(one)
        added += one
    }

    /** The two newer ones of the three: the second one is half of the chain, so it clears it, past them to the one in use. */
    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun retireTwo() {
        made.retire(old[1])
        made.retire(old[2])
    }

    /** Whether a reader finds the one that stays in use throughout. */
    @Operation(nonParallelGroup = "reader")
    fun readerFindsTheOneInUse(): Boolean {
        var found = false
        made.each { if (it === old[0]) found = true }
        return found
    }

    @Validate
    fun everyOneInUseIsListedOnce() {
        val listed = ArrayList<One>()
        made.each { listed += it }
        for (one in added + old[0]) check(listed.count { it === one } == 1) { "listed ${listed.count { it === one }} times" }
    }
}

class MadeLincheckTest {
    @Test
    fun noOperationInUseIsLostWhileOthersAreAddedAndRetired() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(1)
            .actorsAfter(1)
            .iterations(30)
            .invocationsPerIteration(1_000)
            .check(MadeModel::class.java)
}
