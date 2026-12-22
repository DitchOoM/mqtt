package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.WriteClaim
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A queued message's caller taking it back against the session writing it ([WriteClaim] and the bytes it holds), model checked.
 * One use of a pooled publish: the caller's `takeBack` (any thread, any number of times) and the lane's one decision, either to
 * write it (`claimForWrite`) or to settle it unwritten (refused by a limit, session ended), then recycling (`finish`). Exactly
 * one side wins: a message is written or taken back, never both and never neither once the lane reached it; and its bytes go
 * back to the queue's count exactly once, by whoever won, so the count is 0 when both are done and never negative.
 */
internal open class TakeBackModel {
    protected val size = 40L
    protected val claim = WriteClaim()
    protected val held = AtomicLong(size)
    protected val generation = claim.generation()
    protected val written = AtomicInteger(0)
    protected val takenBack = AtomicInteger(0)
    private val laneRan = AtomicInteger(0)

    /** The caller's side: true when this took the message back (and then gives its bytes back). */
    protected open fun decideTakeBack(): Boolean = claim.forTakeBack(generation)

    protected open fun decideWrite(): Boolean = claim.forWrite()

    /** True when the message had been taken back. */
    protected open fun decideFinish(): Boolean = claim.finish()

    private fun takeBackNow(): Boolean {
        if (!decideTakeBack()) return false
        check(held.addAndGet(-size) >= 0) { "bytes given back twice" }
        return true
    }

    @Operation
    fun takeBack() {
        if (takeBackNow()) takenBack.incrementAndGet()
    }

    /** The lane reaches the message: writes it unless it was taken back, then recycles it. */
    @Operation(nonParallelGroup = "lane")
    fun laneWrites() {
        if (laneRan.getAndIncrement() != 0) return
        if (decideWrite()) written.incrementAndGet()
        recycle()
    }

    /** The lane settles the message without writing it (a limit refused it, the session ended), then recycles it. */
    @Operation(nonParallelGroup = "lane")
    fun laneSettlesUnwritten() {
        if (laneRan.getAndIncrement() != 0) return
        recycle()
    }

    private fun recycle() {
        if (!decideFinish()) check(held.addAndGet(-size) >= 0) { "bytes given back twice" }
    }

    @Validate
    fun oneSideWonAndTheBytesWentBackOnce() {
        val wrote = written.get()
        val took = takenBack.get()
        check(took <= 1) { "taken back $took times" }
        check(wrote + took <= 1) { "written $wrote and taken back $took" }
        if (laneRan.get() == 1) {
            check(held.get() == 0L) { "the lane is done and ${held.get()} bytes are still counted" }
        } else {
            check(held.get() == size - took * size) { "bytes ${held.get()} with $took taken back" }
        }
    }
}

/** Control: the same decisions with a look, then an act (no compare-and-set). MUST fail. */
internal class LookThenActTakeBackModel : TakeBackModel() {
    private val state = AtomicInteger(0)

    override fun decideTakeBack(): Boolean {
        if (state.get() != 0) return false
        state.set(2)
        return true
    }

    override fun decideWrite(): Boolean {
        if (state.get() != 0) return state.get() == 1
        state.set(1)
        return true
    }

    override fun decideFinish(): Boolean = state.get() == 2
}

private fun options() =
    ModelCheckingOptions()
        .iterations(50)
        .invocationsPerIteration(2_000)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)

class TakeBackLincheckTest {
    @Test
    fun aMessageIsWrittenOrTakenBackNeverBothAndItsBytesGoBackOnce() = options().check(TakeBackModel::class.java)
}

class LookThenActTakeBackLincheckTest {
    @Test
    fun theControlThatLooksThenActsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LookThenActTakeBackModel::class.java) }
    }
}
