package com.ditchoom.mqtt.core

import com.ditchoom.buffer.ReadBuffer
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** A [LentTopicName] was used after the block it was lent to ended: [LentTopicName.owned] copies it inside the block. */
class LentTopicAfterScope
    @PublishedApi
    internal constructor() : IllegalStateException() {
        override val message: String get() = "a lent topic was used after the block it was lent to: copy it inside (owned())"
    }

/**
 * A received topic name as a view of the received bytes: no copy, no allocation. One number, a lease, checked on every use:
 * once the block it was lent to ends ([TopicName.lend], a handler's message) every use throws [LentTopicAfterScope], a
 * kept copy of it included. The same shape as socket's `Lent`.
 */
@JvmInline
value class LentTopicName
    @PublishedApi
    internal constructor(
        internal val lease: Long,
    ) {
        /** The size of the topic's UTF-8 encoding; 0 only for a PUBLISH that names its topic by an alias (5.0). */
        val utf8Length: Int get() = LentTopics.read(lease) { it.length }

        /** Whether [filter] matches this name (§4.7). */
        fun matches(filter: TopicFilter): Boolean = LentTopics.read(lease) { filter.matchesValidated(it.bytes, it.at, it.length) }

        fun startsWith(prefix: Topic): Boolean =
            LentTopics.read(lease) { TopicBytes.startsWith(it.bytes, it.at, it.length, prefix.bytes(), 0, prefix.utf8Length) }

        /** The hash an owned [TopicName] of the same bytes has (one more pass). */
        fun hash(): Int = LentTopics.read(lease) { TopicBytes.hashOf(it.bytes, it.at, it.length) }

        fun contentEquals(other: TopicName): Boolean =
            LentTopics.read(lease) { it.length == other.utf8Length && sameBytesAt(it.bytes, it.at, other.utf8) }

        /** An owned copy that outlives the block. */
        fun owned(): TopicName =
            LentTopics.read(lease) { s ->
                TopicName.parse(s.bytes, s.at, s.length).fold({ it }, { error("validated when it was lent") })
            }

        /** The text. Allocates the string. */
        override fun toString(): String =
            if (LentTopics.isOpen(lease)) {
                LentTopics.read(lease) { s -> decodeAt(s.bytes, s.at, s.length, (s.at until s.at + s.length).all { s.bytes[it] >= 0 }) }
            } else {
                "LentTopicName(over)"
            }

        companion object {
            /** A lent topic whose lease is already over: every use throws. What an unbound holder starts as. */
            val Over: LentTopicName = LentTopicName(0L)

            /**
             * Lends the [length] bytes at [at] of [buffer], already validated as a topic name (or empty, for an aliased
             * PUBLISH), until [end]. For the codecs and the client; [TopicName.lend] is the way to lend a name.
             */
            @MqttCodecInternals
            fun open(
                buffer: ReadBuffer,
                at: Int,
                length: Int,
            ): LentTopicName = lend(buffer, at, length)

            /** Ends [lent]'s lease: every later use of it, and of every copy of it, throws. */
            @MqttCodecInternals
            fun close(lent: LentTopicName) = end(lent)

            @PublishedApi
            internal fun lend(
                buffer: ReadBuffer,
                at: Int,
                length: Int,
            ): LentTopicName = LentTopicName(LentTopics.lend(buffer, at, length))

            @PublishedApi
            internal fun end(lent: LentTopicName) = LentTopics.end(lent.lease)
        }
    }

/**
 * What the process has lent now: a lease is a number, its slot's index in the low [INDEX_BITS] bits and, above them, which
 * lending of that slot it is. Ending a lease ends that number for good, so a stale one is refused even while its slot
 * lends other bytes. Lock-free: free slots wait on one stack whose top carries a count, so a slot that left and came back
 * meanwhile fails the compare-and-set. Slots are never removed; at most as many exist as blocks ever ran at once.
 */
@OptIn(ExperimentalAtomicApi::class)
@PublishedApi
internal object LentTopics {
    @PublishedApi
    internal class Slot(
        val index: Int,
    ) {
        /** The open lease, or [OVER]. Volatile: a lease ended on one thread is over on every other. */
        @Volatile @PublishedApi
        internal var open = OVER

        /** The last lease this slot had. Written only by whoever holds the slot. */
        var last: Long = index.toLong()

        @Volatile @PublishedApi
        internal var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        @Volatile @PublishedApi
        internal var at = 0

        @Volatile @PublishedApi
        internal var length = 0

        /** The next free slot's place in the stack (index + 1), 0 at the bottom. */
        @Volatile var below = 0
    }

    private val slots = AtomicReference<Array<Slot>>(emptyArray())
    private val free = AtomicLong(0)

    @PublishedApi
    internal fun lend(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Long {
        val slot = take()
        val lease = slot.last + (1L shl INDEX_BITS)
        slot.last = lease
        slot.bytes = bytes
        slot.at = at
        slot.length = length
        slot.open = lease
        return lease
    }

    @PublishedApi
    internal fun end(lease: Long) {
        val slot = slot(lease)
        slot.open = OVER
        slot.bytes = ReadBuffer.EMPTY_BUFFER
        give(slot)
    }

    fun isOpen(lease: Long): Boolean {
        val all = slots.load()
        val index = indexOf(lease)
        return lease != OVER && index < all.size && all[index].open == lease
    }

    /** Runs [use] on the lent bytes; throws [LentTopicAfterScope] when [lease] is over, before or by the time [use] is done. */
    inline fun <R> read(
        lease: Long,
        use: (Slot) -> R,
    ): R {
        val slot = slot(lease)
        val result = use(slot)
        if (slot.open != lease) throw LentTopicAfterScope()
        return result
    }

    /** Open leases now: a quiet table has none. */
    fun openCount(): Int = slots.load().count { it.open != OVER }

    @PublishedApi
    internal fun slot(lease: Long): Slot {
        val all = slots.load()
        val index = indexOf(lease)
        // A lease of 0 is none; no slot lends it.
        if (lease == OVER || index >= all.size) throw LentTopicAfterScope()
        val slot = all[index]
        if (slot.open != lease) throw LentTopicAfterScope()
        return slot
    }

    @PublishedApi
    internal fun indexOf(lease: Long): Int = (lease and INDEX_MASK).toInt()

    private fun take(): Slot {
        while (true) {
            val seen = free.load()
            val place = (seen and LOW_32).toInt()
            if (place == 0) {
                grow()
                continue
            }
            val slot = slots.load()[place - 1]
            if (free.compareAndSet(seen, next(seen, slot.below))) return slot
        }
    }

    private fun give(slot: Slot) {
        while (true) {
            val seen = free.load()
            slot.below = (seen and LOW_32).toInt()
            if (free.compareAndSet(seen, next(seen, slot.index + 1))) return
        }
    }

    private fun next(
        seen: Long,
        place: Int,
    ): Long = (((seen ushr 32) + 1) shl 32) or place.toLong()

    private fun grow() {
        val now = slots.load()
        val added = maxOf(FIRST_SLOTS, now.size)
        if (now.size + added > INDEX_MASK) throw TooManyLentTopics()
        val grown = Array(now.size + added) { if (it < now.size) now[it] else Slot(it) }
        // Lost to another growth: look again.
        if (slots.compareAndSet(now, grown)) for (i in now.size until grown.size) give(grown[i])
    }

    private const val INDEX_BITS = 20
    private const val INDEX_MASK = (1L shl INDEX_BITS) - 1
    private const val LOW_32 = 0xFFFF_FFFFL
    private const val FIRST_SLOTS = 16

    /** No lease: what a slot holds while it lends nothing. No lease is ever this, because lendings count from one. */
    @PublishedApi internal const val OVER = 0L
}

/** A million topics are lent at once: they are not ending. */
class TooManyLentTopics internal constructor() : IllegalStateException()
