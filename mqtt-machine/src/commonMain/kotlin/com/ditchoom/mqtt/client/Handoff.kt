package com.ditchoom.mqtt.client

import com.ditchoom.outcome.End
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume

/** An object a [Pool] keeps: the link to the next free one, meaningful only while it is free. */
internal interface Pooled {
    var nextFree: Pooled?

    /** 1 while the object is in its pool: giving one back twice then fails at once, instead of letting two takers share it. */
    val inPool: AtomicInt
}

/** Whether a [Listed] object is still used. */
internal enum class Retirement { InUse, Retired }

/** An object in a [Made]: the link to the one made before it. */
internal interface Listed {
    var olderMade: Listed?
    var isRetired: Retirement
}

/**
 * Every object made, newest first: a chain through the objects themselves, so adding one costs the same however many there are. [add]
 * from any thread; [retire] on the lane only; [each] from any thread, and it may still show one that was retired meanwhile.
 */
internal class Made<T : Listed> {
    private val newest = AtomicReference<Listed?>(null)

    // Retired and still in the chain, and how many are in it: lane only, but [size] counts every add.
    private var retired = 0
    private val size = AtomicInt(0)

    fun add(one: T) {
        while (true) {
            val now = newest.load()
            one.olderMade = now
            if (newest.compareAndSet(now, one)) break
        }
        size.addAndFetch(1)
    }

    /** [one] is not used again. The chain is cleared of retired ones when they are half of it, so each costs a constant share of that. */
    fun retire(one: T) {
        one.isRetired = Retirement.Retired
        if (++retired * 2 >= size.load()) clear()
    }

    private fun clear() {
        var kept = newest.load() ?: return
        // The newest one stays whatever it is: only adding changes that link, and it is cleared once it is not the newest.
        var gone = 0
        while (true) {
            val older = kept.olderMade ?: break
            if (older.isRetired == Retirement.Retired) {
                kept.olderMade = older.olderMade
                gone++
            } else {
                kept = older
            }
        }
        retired -= gone
        size.addAndFetch(-gone)
    }

    fun each(block: (T) -> Unit) {
        var at = newest.load()
        while (at != null) {
            @Suppress("UNCHECKED_CAST")
            if (at.isRetired == Retirement.InUse) block(at as T)
            at = at.olderMade
        }
    }
}

/**
 * Free objects, reused so steady state allocates nothing. Lock-free: [give] from any thread; [take] from any thread, one
 * taker at a time through a token (a pop then never meets a node popped and pushed back under it); a taker that finds
 * the token held, or the pool empty, makes a new one.
 */
internal class Pool<T : Pooled>(
    private val make: () -> T,
) {
    private val head = AtomicReference<Pooled?>(null)
    private val taking = AtomicInt(0)

    fun take(): T {
        if (taking.compareAndSet(0, 1)) {
            try {
                while (true) {
                    val top = head.load() ?: break
                    if (head.compareAndSet(top, top.nextFree)) {
                        top.nextFree = null
                        top.inPool.store(0)
                        @Suppress("UNCHECKED_CAST")
                        return top as T
                    }
                }
            } finally {
                taking.store(0)
            }
        }
        return make()
    }

    /** Hands each free object to [each], emptying the pool: the client has ended, and what they hold is given back. */
    fun drain(each: (T) -> Unit) {
        while (true) {
            val top = head.load() ?: return
            if (head.compareAndSet(top, top.nextFree)) {
                top.nextFree = null
                top.inPool.store(0)
                @Suppress("UNCHECKED_CAST")
                each(top as T)
            }
        }
    }

    fun give(item: T) {
        check(item.inPool.compareAndSet(0, 1)) { "$item was given back to its pool twice" }
        while (true) {
            val top = head.load()
            item.nextFree = top
            if (head.compareAndSet(top, item)) return
        }
    }
}

/**
 * The hand-off from the session's lane to one subscription's handler: a bounded single-producer, single-consumer ring.
 * The lane [offer]s (never blocks); the handler's coroutine [poll]s and parks in [awaitMore] when it finds nothing. Ends
 * once with [end]; what is queued then is still polled. Lock-free; a park allocates its continuation, a full ring never.
 */
internal class Handoff<T : Any>(
    capacity: Int,
) {
    private val size = 1 shl (Int.SIZE_BITS - (capacity - 1).countLeadingZeroBits())
    private val mask = size - 1
    private val slots = AtomicArray<Any?>(size) { null }
    private val tail = AtomicLong(0)
    private val head = AtomicLong(0)
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)

    @PublishedApi internal val ended = AtomicReference<End?>(null)
    private val consumer = AtomicInt(0)

    /** Becomes the one consumer; false while another is. */
    fun claim(): Boolean = consumer.compareAndSet(0, 1)

    /** Stops being the consumer. */
    fun unclaim() = consumer.store(0)

    /** Lane only. False when the ring is full or ended: nothing was taken. */
    fun offer(item: T): Boolean {
        if (ended.load() != null) return false
        val t = tail.load()
        if (t - head.load() >= size) return false
        slots.storeAt((t and mask.toLong()).toInt(), item)
        tail.store(t + 1)
        wake()
        return true
    }

    /** Consumer only: the next item, or null when none is queued now. */
    fun poll(): T? {
        val h = head.load()
        if (h == tail.load()) return null
        val i = (h and mask.toLong()).toInt()

        @Suppress("UNCHECKED_CAST")
        val item = slots.loadAt(i) as T
        slots.storeAt(i, null)
        head.store(h + 1)
        return item
    }

    /** Whether an [offer] would find room. Lane only. */
    fun hasRoom(): Boolean = tail.load() - head.load() < size && ended.load() == null

    /** Whether nothing is queued now. Any thread. */
    fun isEmpty(): Boolean = head.load() == tail.load()

    /** How it ended, once [end] was called; null while open. */
    fun endedWith(): End? = ended.load()

    /**
     * Consumer only: the next item, suspending while none is queued; null once the hand-off ended and everything queued
     * before the end was taken. An item offered just before the end is never left behind: the end is read, then the
     * ring once more.
     */
    @Suppress("NOTHING_TO_INLINE") // inlined so a take that finds an item costs its caller no coroutine frame
    suspend inline fun take(): T? {
        while (true) {
            poll()?.let { return it }
            if (ended.load() != null) return poll()
            awaitMore()
        }
    }

    /** Consumer only: returns once an item is queued or the hand-off ended (at once if either holds now). */
    suspend fun awaitMore() {
        if (head.load() != tail.load() || ended.load() != null) return
        suspendCancellableCoroutine { c ->
            waiter.store(c)
            // An offer or end between the check above and the store saw no waiter: look again, and take back the wake.
            if ((head.load() != tail.load() || ended.load() != null) && waiter.compareAndSet(c, null)) c.resume(Unit)
        }
    }

    /**
     * Ends the hand-off with [end]: later offers are refused; the consumer drains, then sees the end. First end stands:
     * true for it. Any thread.
     */
    fun end(end: End): Boolean {
        if (!ended.compareAndSet(null, end)) return false
        wake()
        return true
    }

    private fun wake() {
        waiter.exchange(null)?.resume(Unit)
    }
}
