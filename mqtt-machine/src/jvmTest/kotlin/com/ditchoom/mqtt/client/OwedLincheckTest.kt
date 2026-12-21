package com.ditchoom.mqtt.client

import kotlinx.coroutines.sync.Semaphore
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Work owed a caller's place ([Owed]), model checked: one place in the session, callers taking it and giving it back,
 * and work that needs it from any thread. Every piece of work runs exactly once, holding the place, and when the threads
 * are done nothing waits while a place is free (no lost wake-up between a failed look for a place and its release).
 */
internal open class OwedModel {
    protected val places = Semaphore(1)
    private val owedCount = AtomicInteger(0)
    private val ranCount = AtomicInteger(0)
    private val running = AtomicInteger(0)
    protected val owed: Owed<Int> = Owed(places) { start() }

    /** A place goes back; the real [Owed.release] also hands it to what waits. */
    protected open fun give() = owed.release()

    private fun start() {
        ranCount.incrementAndGet()
        // It holds the place now: nobody else may.
        check(running.incrementAndGet() == 1) { "two holders of the one place" }
        running.decrementAndGet()
        give()
    }

    @Operation
    fun owe(
        @Param(gen = IntGen::class, conf = "0:2") n: Int,
    ) {
        owedCount.incrementAndGet()
        owed.owe(n)
    }

    /** A caller takes the place and gives it back, as a publish does. */
    @Operation
    fun call() {
        if (!places.tryAcquire()) return
        check(running.incrementAndGet() == 1) { "two holders of the one place" }
        running.decrementAndGet()
        give()
    }

    @Validate
    fun everythingOwedRanOnceOrWaitsForAPlaceThatIsNotFree() {
        val waiting = owed.takeAll()
        check(
            ranCount.get() + waiting.size == owedCount.get(),
        ) { "owed ${owedCount.get()}, ran ${ranCount.get()}, waiting ${waiting.size}" }
        if (waiting.isNotEmpty()) check(!places.tryAcquire()) { "$waiting wait although a place is free" }
    }
}

/** Control: a place that goes back without looking at what waits for it. MUST fail. */
internal class GiveWithoutLookingOwedModel : OwedModel() {
    override fun give() = places.release()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(50)
        .invocationsPerIteration(2_000)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)

class OwedLincheckTest {
    @Test
    fun workOwedAPlaceRunsOnceAndNeverWaitsWhileAPlaceIsFree() = options().check(OwedModel::class.java)
}

class GiveWithoutLookingOwedLincheckTest {
    @Test
    fun theControlThatNeverLooksAtWhatWaitsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(GiveWithoutLookingOwedModel::class.java) }
    }
}
