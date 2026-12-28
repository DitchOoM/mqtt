package com.ditchoom.mqtt.connection

/**
 * A set of the readers of one table of subscriptions, by their position in it: bit `n` is the reader at position `n`. What waits for a
 * reader is found again by it, instead of by looking at everything that waits. Positions are the table's; a new table means new positions.
 */
@kotlin.jvm.JvmInline
internal value class Readers(
    val bits: Long,
) {
    /** Whether no reader is named. */
    val isNone: Boolean get() = bits == 0L

    operator fun plus(other: Readers): Readers = Readers(bits or other.bits)

    operator fun contains(position: Int): Boolean = bits and (1L shl position) != 0L

    companion object {
        /** No reader: what waits for one that does not exist yet, or that this cannot name. */
        val None = Readers(0L)

        /** How many readers can be named: the positions `0 until MAX`; a table with more names none. */
        const val MAX = 63

        fun at(position: Int): Readers = Readers(1L shl position)
    }
}
