package com.ditchoom.mqtt.client

import kotlin.concurrent.atomics.AtomicLong

/**
 * The received packet a handler reads, as the handle of its bytes. Whoever is done with it last closes it, once: the handler when it
 * ends ([end]), or the lane when the handler ended while the lane looked at the packet ([borrow]).
 */
internal class HeldPacket {
    // The handle, or [NONE], or [LENT] while the lane looks at it.
    private val held = AtomicLong(NONE)

    /** The handler gets the packet [handle] names. Only while nothing is held. */
    fun put(handle: Long) = held.store(handle)

    /** The handler is done: [close] gets the handle, unless the lane has it and closes it. Any thread, once for each [put]. */
    inline fun end(close: (Long) -> Unit) {
        val handle = held.exchange(NONE)
        if (handle != LENT) close(handle)
    }

    /** Lane: [look] runs on the handle and nobody closes it meanwhile; [none] when the handler is done. */
    inline fun <R> borrow(
        close: (Long) -> Unit,
        none: () -> R,
        look: (Long) -> R,
    ): R {
        val handle = held.load()
        if (handle == NONE || !held.compareAndSet(handle, LENT)) return none()
        try {
            return look(handle)
        } finally {
            if (!held.compareAndSet(LENT, handle)) close(handle)
        }
    }

    @PublishedApi
    internal companion object {
        /** No handle: they are above 0. */
        const val NONE = 0L
        const val LENT = -1L
    }
}
