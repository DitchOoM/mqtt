package com.ditchoom.mqtt.client

import com.ditchoom.outcome.End
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The lane-to-handler hand-off, model checked: one producer offering (the lane), one consumer taking and parking when
 * empty (the handler's coroutine), and an end are **linearizable against the hand-off run sequentially**. A lost
 * wake-up (an offer between the consumer's empty check and its park) leaves the consumer suspended where the sequential
 * run returns, and fails. It found one real bug: a consumer that read the end after an empty poll left behind an item
 * offered just before the end; `take` now reads the end, then the ring once more.
 *
 * [NoRecheckHandoffLincheckTest] is the control: a park without the look-again after publishing the waiter. It MUST fail.
 */
class HandoffModel {
    private val h = Handoff<Int>(2)

    @Operation(nonParallelGroup = "producer")
    fun offer(v: Int): Boolean = h.offer(v)

    @Operation(nonParallelGroup = "consumer")
    suspend fun take(): Int = h.take() ?: -1

    @Operation(nonParallelGroup = "producer")
    fun end() = h.end(End.WeFinished)
}

/** Control: a park that publishes its waiter and never looks again. */
class NoRecheckHandoffModel {
    private val items = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)

    @Operation(nonParallelGroup = "producer")
    fun offer(v: Int): Boolean {
        items.add(v)
        waiter.getAndSet(null)?.resume(Unit)
        return true
    }

    @Operation(nonParallelGroup = "consumer")
    suspend fun take(): Int {
        while (true) {
            val v = items.poll()
            if (v != null) return v
            suspendCancellableCoroutine { c -> waiter.set(c) }
        }
    }
}

/**
 * The pool, model checked against its one promise: an object is never held by two takers at once (an ABA pop would hand
 * out an object already handed out). Any number of threads take and give.
 */
class PoolModel {
    private class Item : Pooled {
        override var nextFree: Pooled? = null
        override val inPool = kotlin.concurrent.atomics.AtomicInt(0)
        val held = AtomicBoolean(false)
    }

    private val made = AtomicLong(0)
    private val pool =
        Pool {
            made.incrementAndGet()
            Item()
        }

    init {
        repeat(2) { pool.give(Item()) }
    }

    @Operation
    fun takeHoldGive() {
        val item = pool.take()
        check(item.held.compareAndSet(false, true)) { "handed out twice" }
        item.held.set(false)
        pool.give(item)
    }

    @Operation
    fun takeTwoGiveTwo() {
        val a = pool.take()
        val b = pool.take()
        check(a !== b && a.held.compareAndSet(false, true) && b.held.compareAndSet(false, true)) { "handed out twice" }
        a.held.set(false)
        b.held.set(false)
        pool.give(b)
        pool.give(a)
    }
}

/**
 * The pool at the end of a run: [Pool.drain] frees what the pool holds while publishers still take and give back. An object
 * a taker holds is never handed to the drain's `each` (which frees its buffer), and the other way round.
 */
class PoolDrainModel {
    private class Item : Pooled {
        override var nextFree: Pooled? = null
        override val inPool = kotlin.concurrent.atomics.AtomicInt(0)
        val held = AtomicBoolean(false)
    }

    private val pool = Pool { Item() }

    init {
        repeat(2) { pool.give(Item()) }
    }

    @Operation
    fun takeHoldGive() {
        val item = pool.take()
        check(item.held.compareAndSet(false, true)) { "handed to a taker while it is being freed" }
        item.held.set(false)
        pool.give(item)
    }

    @Operation
    fun drain() {
        pool.drain { check(it.held.compareAndSet(false, true)) { "freed while a taker holds it" }.also { _ -> it.held.set(false) } }
    }
}

/**
 * The op pool under cancellation, as `ClientCore.acquirePlace` uses it: a publish takes an op, waits for a place, and gives the
 * op back on every way out, once. A caller cancelled while it waits must not give its op back a second time (two later
 * publishes would share it): [Pool.give] refuses a second give, which fails the run, and no op is held by two publishes at once.
 */
class PublishPoolCancellationModel {
    private class Item : Pooled {
        override var nextFree: Pooled? = null
        override val inPool = kotlin.concurrent.atomics.AtomicInt(0)
        val held = AtomicBoolean(false)
    }

    private val places = kotlinx.coroutines.sync.Semaphore(1)
    private val pool = Pool { Item() }

    init {
        repeat(2) { pool.give(Item()) }
    }

    @Operation(cancellableOnSuspension = true)
    suspend fun publish() {
        val op = pool.take()
        check(op.held.compareAndSet(false, true)) { "two publishes hold one op" }
        try {
            places.acquire()
        } catch (e: Throwable) {
            op.held.set(false)
            pool.give(op)
            throw e
        }
        op.held.set(false)
        pool.give(op)
        places.release()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(60)
        .invocationsPerIteration(2_000)
        .threads(2)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(1)

class HandoffLincheckTest {
    @Test
    fun theHandoffIsLinearizableAndLosesNoWakeUp() = options().check(HandoffModel::class.java)
}

class NoRecheckHandoffLincheckTest {
    @Test
    fun theControlLosesAWakeUpAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(NoRecheckHandoffModel::class.java) }
    }
}

class PoolLincheckTest {
    @Test
    fun noObjectIsHeldTwice() = options().threads(3).check(PoolModel::class.java)
}

class PoolDrainLincheckTest {
    @Test
    fun noObjectIsFreedWhileATakerHoldsIt() = options().threads(3).check(PoolDrainModel::class.java)
}

class PublishPoolCancellationLincheckTest {
    @Test
    fun aCancelledPublishGivesItsOpBackOnceAndNoOpIsHeldTwice() = options().threads(3).check(PublishPoolCancellationModel::class.java)
}
