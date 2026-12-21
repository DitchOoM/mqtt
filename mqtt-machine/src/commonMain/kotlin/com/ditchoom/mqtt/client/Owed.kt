package com.ditchoom.mqtt.client

import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.atomics.AtomicReference

/**
 * Work that needs one of the callers' places and found none free: it waits here until one is. Every place goes back
 * through [release], and each [release] and each [owe] ends by handing free places to what waits, so work that waits
 * while a place is free cannot be left behind: either the place was free when [owe] looked, or its release looks after
 * the work was queued.
 */
internal class Owed<T : Any>(
    private val places: Semaphore,
    private val start: (T) -> Unit,
) {
    private sealed interface Next<out T> {
        object Nobody : Next<Nothing>

        class One<T>(
            val item: T,
        ) : Next<T>
    }

    private val waiting = AtomicReference<List<T>>(emptyList())

    /** [item] runs (through `start`) as soon as a place is free, holding it: `start` owes the place back through [release]. */
    fun owe(item: T) {
        while (true) {
            val now = waiting.load()
            if (waiting.compareAndSet(now, now + item)) break
        }
        drain()
    }

    /** Gives back a caller's place, then lets what waits have it. */
    fun release() {
        places.release()
        drain()
    }

    /** What still waits: the session ended, and nothing will run it. */
    fun takeAll(): List<T> = waiting.exchange(emptyList())

    private fun drain() {
        while (waiting.load().isNotEmpty()) {
            if (!places.tryAcquire()) return
            when (val next = pop()) {
                Next.Nobody -> places.release()
                is Next.One -> start(next.item)
            }
        }
    }

    private fun pop(): Next<T> {
        while (true) {
            val now = waiting.load()
            if (now.isEmpty()) return Next.Nobody
            if (waiting.compareAndSet(now, now.subList(1, now.size))) return Next.One(now[0])
        }
    }
}
