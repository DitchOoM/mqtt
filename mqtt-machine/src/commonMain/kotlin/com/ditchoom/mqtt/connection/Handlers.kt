package com.ditchoom.mqtt.connection

import com.ditchoom.sansio.Nanos
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration

/**
 * The messages of a session with a store that are with their handlers now. From [close] on none begins: what is still queued is not handled
 * here, and stays with whoever answers for it, the server or the store. Those that began are waited for, so that "handled" is stored and a
 * later run does not handle them again. One compare-and-set decides between a handler that begins and the close; any thread.
 */
internal class Handlers(
    /** Told once, when none is at work any more after [close]; at once by whoever ends last, on its thread. Not told when none was at work. */
    private val quiet: () -> Unit,
) {
    // How many are at work, from bit 1 on; bit 0 once closed.
    private val word = AtomicLong(0)
    private val by = AtomicLong(Long.MAX_VALUE)

    /** When DISCONNECT leaves whatever the handlers do. */
    val disconnectBy: Nanos get() = Nanos(by.load())

    val isClosed: Boolean get() = word.load() and CLOSED != 0L

    /** Whether none is at work. Once that is so after [close], it stays so. */
    val isQuiet: Boolean get() = word.load() <= CLOSED

    /** A message's first handler begins: true when it may. */
    fun begin(): Boolean {
        while (true) {
            val now = word.load()
            if (now and CLOSED != 0L) return false
            if (word.compareAndSet(now, now + ONE)) return true
        }
    }

    /** Every handler of a message that began is done, and its place is settled. */
    fun end() {
        if (word.addAndFetch(-ONE) == CLOSED) quiet()
    }

    /**
     * The session closes at [now], within [within]: half of that is for the handlers, so that DISCONNECT still reaches the server and the
     * server has time to end the link. The strictest close counts.
     */
    fun close(
        now: Nanos,
        within: Duration,
    ) {
        val half = now.after(within / 2)
        while (true) {
            val before = by.load()
            if (half >= before || by.compareAndSet(before, half)) break
        }
        while (true) {
            val before = word.load()
            if (before and CLOSED != 0L || word.compareAndSet(before, before or CLOSED)) return
        }
    }

    private companion object {
        const val CLOSED = 1L
        const val ONE = 2L
    }
}

/** Whether one message reaches its handlers: decided once for all of them. */
internal class HandOut {
    private val state = AtomicInt(ALWAYS)

    /** Lane: the message is queued next, and [handlers] has a say in whether it is handled. */
    fun counted() = state.store(QUEUED)

    /** Lane: the message is queued next, and is handled whenever a handler comes to it. */
    fun always() = state.store(ALWAYS)

    /** A handler comes to the message: whether it handles it. */
    fun begins(handlers: Handlers): Boolean {
        while (true) {
            when (state.load()) {
                ALWAYS, BEGUN -> return true
                WITHHELD -> return false
                else ->
                    if (!handlers.begin()) {
                        if (state.compareAndSet(QUEUED, WITHHELD)) return false
                    } else if (state.compareAndSet(QUEUED, BEGUN)) {
                        return true
                    } else {
                        // Another handler of the same message decided it meanwhile.
                        handlers.end()
                    }
            }
        }
    }

    /** A handler that is gone lets go of the message: unhandled, unless the session closes, which leaves it to a later run. */
    fun dropped(handlers: Handlers) {
        if (handlers.isClosed) {
            val _ = state.compareAndSet(QUEUED, WITHHELD)
        }
    }

    /** Every handler let go of the message. */
    fun end(): Ended =
        when (state.load()) {
            BEGUN -> Ended.Handled
            WITHHELD -> Ended.Withheld
            else -> Ended.LetGo
        }

    enum class Ended {
        /** At least one handled it. [Handlers.end] is owed. */
        Handled,

        /** Nobody did, and nothing is said to the server. */
        Withheld,

        /** Its place is settled, and [Handlers] does not know of it. */
        LetGo,
    }

    private companion object {
        const val ALWAYS = 0
        const val QUEUED = 1
        const val BEGUN = 2
        const val WITHHELD = 3
    }
}
