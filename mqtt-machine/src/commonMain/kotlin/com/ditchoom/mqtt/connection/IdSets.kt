package com.ditchoom.mqtt.connection

/** A set of packet identifiers (1 to 65535) with cheap iteration while it holds few. Allocates only when built. */
internal class IdSet {
    private val words = LongArray(WORDS)
    var size: Int = 0
        private set

    fun add(id: Int) {
        val w = id ushr 6
        val bit = 1L shl (id and 63)
        if (words[w] and bit == 0L) {
            words[w] = words[w] or bit
            size++
        }
    }

    operator fun contains(id: Int): Boolean = words[id ushr 6] and (1L shl (id and 63)) != 0L

    /** The smallest identifier held; call only when [size] is above zero. */
    fun first(): Int {
        for (w in 0 until WORDS) {
            val v = words[w]
            if (v != 0L) return (w shl 6) + v.countTrailingZeroBits()
        }
        throw NoSuchElementException()
    }

    fun remove(id: Int) {
        val w = id ushr 6
        val bit = 1L shl (id and 63)
        if (words[w] and bit != 0L) {
            words[w] = words[w] and bit.inv()
            size--
        }
    }

    fun clear() {
        words.fill(0)
        size = 0
    }

    private companion object {
        const val WORDS = 0x10000 / 64
    }
}

/** Packet identifiers in the order they were added, each once: what must leave in the order it came. Grows; allocates only then. */
internal class IdQueue {
    private val held = IdSet()
    private var ids = IntArray(16)
    private var head = 0
    val size: Int get() = held.size

    fun add(id: Int) {
        if (id in held) return
        if (size == ids.size) {
            val from = ids
            ids = IntArray(from.size * 2) { from[(head + it) % from.size] }
            head = 0
        }
        ids[(head + size) % ids.size] = id
        held.add(id)
    }

    /** The one added first; call only when [size] is above zero. */
    fun first(): Int = ids[head]

    fun remove(id: Int) {
        if (id !in held) return
        var at = 0
        while (ids[(head + at) % ids.size] != id) at++
        while (at > 0) {
            ids[(head + at) % ids.size] = ids[(head + at - 1) % ids.size]
            at--
        }
        head = (head + 1) % ids.size
        held.remove(id)
    }

    fun clear() {
        head = 0
        held.clear()
    }
}

/**
 * What became of each inbound QoS 1/2 PUBLISH by its packet identifier, two bits each: none, being handled, handled,
 * or abandoned (acknowledged with a failure). A redelivery (DUP) of a handled one is acknowledged from here without
 * running the handler again. Survives links; cleared when the server starts a fresh session.
 */
internal class HandledRecord {
    private val words = LongArray(0x10000 * 2 / 64)

    operator fun get(id: Int): Int = ((words[id ushr 5] ushr ((id and 31) shl 1)) and 3).toInt()

    operator fun set(
        id: Int,
        state: Int,
    ) {
        val w = id ushr 5
        val shift = (id and 31) shl 1
        words[w] = (words[w] and (3L shl shift).inv()) or (state.toLong() shl shift)
    }

    fun clear() = words.fill(0)

    companion object {
        const val NONE = 0
        const val IN_PROGRESS = 1
        const val DONE = 2
        const val ABANDONED = 3
    }
}
