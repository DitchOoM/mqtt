package com.ditchoom.mqtt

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

        /** Whether [filter], a subscription's filter encoded once ([EncodedTopic.encode]), matches this name (§4.7). */
        fun matches(filter: EncodedTopic): Boolean = LentTopics.read(lease) { filter.matchesValidated(it.bytes, it.at, it.length) }

        /**
         * Routes this name against [filters] in one pass: the lease is checked once around the whole pass, not once a filter.
         * Writes the index of each matching filter to [hits] (at least `filters.size` long) and returns how many matched.
         * Throws [LentTopicAfterScope] when the lease is over before, or by the time, the pass is done; [hits] is then to be discarded.
         */
        fun matchAll(
            filters: Array<out EncodedTopic>,
            hits: IntArray,
        ): Int {
            require(hits.size >= filters.size) { "hits is shorter than filters" }
            return LentTopics.read(lease) { it.matchAllInto(filters, hits) }
        }

        /** The same one-check pass for owned [names]: writes the index of each name equal to this one to [hits]; returns the count. */
        fun equalAll(
            names: Array<out EncodedTopic>,
            hits: IntArray,
        ): Int {
            require(hits.size >= names.size) { "hits is shorter than names" }
            return LentTopics.read(lease) { it.equalAllInto(names, hits) }
        }

        fun startsWith(prefix: Topic): Boolean =
            LentTopics.read(lease) { TopicBytes.startsWithText(it.bytes, it.at, it.length, prefix.toString()) }

        /** The hash a [TopicName] (and an [EncodedTopic]) of the same bytes has (one more pass). */
        fun hash(): Int = LentTopics.read(lease) { TopicBytes.hashOf(it.bytes, it.at, it.length) }

        fun contentEquals(other: TopicName): Boolean =
            LentTopics.read(lease) { it.length == other.utf8Length && TopicBytes.equalsText(it.bytes, it.at, it.length, other.toString()) }

        fun contentEquals(other: EncodedTopic): Boolean =
            LentTopics.read(lease) { it.length == other.utf8Length && sameBytesAt(it.bytes, it.at, other.utf8, it.length) }

        /** How many levels (the texts between `/`) the topic has: one more than its separators. Reads the lent bytes in place. */
        @MqttCodecInternals
        fun levelCount(): Int =
            LentTopics.read(lease) { s ->
                var n = 1
                val slash = '/'.code.toByte()
                for (i in 0 until s.length) if (s.bytes[s.at + i] == slash) n++
                n
            }

        /**
         * Points [into] at level [index] (from 0) of this topic, in place: nothing is copied and nothing is made. [into] is good until the
         * next call that points it, or until the block this topic is lent to ends. Throws [IndexOutOfBoundsException] for a level it has not.
         */
        @MqttCodecInternals
        fun levelAt(
            index: Int,
            into: TopicLevelText,
        ): TopicLevelText {
            LentTopics.read(lease) { s ->
                val slash = '/'.code.toByte()
                var level = 0
                var start = 0
                var i = 0
                while (i < s.length && level < index) {
                    if (s.bytes[s.at + i] == slash) {
                        level++
                        start = i + 1
                    }
                    i++
                }
                if (level < index) throw IndexOutOfBoundsException("topic level $index")
                var end = start
                while (end < s.length && s.bytes[s.at + end] != slash) end++
                into.point(lease, start, end - start)
            }
            return into
        }

        /** An owned copy that outlives the block. */
        fun owned(): TopicName =
            LentTopics.read(lease) { s ->
                TopicName.parse(s.bytes, s.at, s.length).fold({ it }, { error("validated when it was lent") })
            }

        /** The text. Allocates the string. */
        override fun toString(): String =
            if (LentTopics.isOpen(lease)) {
                LentTopics.read(
                    lease,
                ) { s -> TopicBytes.decode(s.bytes, s.at, s.length, (s.at until s.at + s.length).all { s.bytes[it] >= 0 }) }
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

            /** Lends [name]'s own bytes until [end]: a topic the client resolved (a Topic Alias) read the way a received one is. */
            @MqttCodecInternals
            fun over(name: EncodedTopic): LentTopicName = lend(name.utf8, 0, name.utf8Length)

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

/** The unchecked passes of [LentTopicName.matchAll] and [equalAll]: only inside [LeaseTable.read], which checks around them. */
internal fun LeaseTable.Slot.matchAllInto(
    filters: Array<out EncodedTopic>,
    hits: IntArray,
): Int {
    var n = 0
    for (i in filters.indices) if (filters[i].matchesValidated(bytes, at, length)) hits[n++] = i
    return n
}

internal fun LeaseTable.Slot.equalAllInto(
    names: Array<out EncodedTopic>,
    hits: IntArray,
): Int {
    val hash = TopicBytes.hashOf(bytes, at, length)
    var n = 0
    for (i in names.indices) {
        val name = names[i]
        if (name.hash == hash && length == name.utf8Length && sameBytesAt(bytes, at, name.utf8, length)) hits[n++] = i
    }
    return n
}

/**
 * What the process has lent now. A lease is a number: its slot's index in the low [INDEX_BITS] bits and, above them, the
 * slot's generation when it was lent. A slot's generation is even while it lends and odd while it does not (it is bumped
 * to even after the bytes are in place, to odd when the lending ends), so a lease is live exactly while its slot still
 * reads that generation, and a stale one is refused even after the slot lends other bytes.
 *
 * A reader is a seqlock: it reads the generation, reads the lent bytes (plain fields), does its work, reads the generation
 * again, and throws [LentTopicAfterScope] when either read is not its lease's generation; so a use from another thread that
 * overlaps the end or the reuse never returns data of the other lending and never surfaces as an index error (an exception
 * from work that raced a reuse is the same refusal). Lock-free: free slots wait on one stack whose top carries a count, so a
 * slot that left and came back meanwhile fails the compare-and-set. Slots are never removed; at most as many exist as blocks
 * ever ran at once.
 */
@OptIn(ExperimentalAtomicApi::class)
@PublishedApi
internal open class LeaseTable {
    @PublishedApi
    internal class Slot(
        val index: Int,
    ) {
        /** Even while this slot lends, odd while it does not. Volatile: the release/acquire pair of the seqlock. */
        @Volatile @PublishedApi
        internal var gen = 1L

        /** Written only by whoever holds the slot, while [gen] is odd; read plain by lease holders between two reads of [gen]. */
        @PublishedApi
        internal var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        @PublishedApi
        internal var at = 0

        @PublishedApi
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
        slot.bytes = bytes
        slot.at = at
        slot.length = length
        val gen = slot.gen + 1
        // Release: the bytes above are in place for whoever reads this generation.
        slot.gen = gen
        return (gen shl INDEX_BITS) or slot.index.toLong()
    }

    @PublishedApi
    internal fun end(lease: Long) {
        val slot = slot(lease)
        slot.gen = (lease ushr INDEX_BITS) + 1
        slot.bytes = ReadBuffer.EMPTY_BUFFER
        give(slot)
    }

    fun isOpen(lease: Long): Boolean {
        val all = slots.load()
        val index = indexOf(lease)
        return lease != OVER && index < all.size && all[index].gen == lease ushr INDEX_BITS
    }

    /**
     * Runs [use] on the lent bytes; throws [LentTopicAfterScope] when [lease] is over before, or by the time, [use] is done.
     * An exception [use] throws while the lease went over is that refusal too: it ran on bytes of another lending.
     */
    inline fun <R> read(
        lease: Long,
        use: (Slot) -> R,
    ): R {
        val slot = slot(lease)
        val result =
            try {
                use(slot)
            } catch (e: Exception) {
                if (slot.gen != lease ushr INDEX_BITS) throw LentTopicAfterScope()
                throw e
            }
        if (slot.gen != lease ushr INDEX_BITS) throw LentTopicAfterScope()
        return result
    }

    /** Open leases now: a quiet table has none. */
    fun openCount(): Int = slots.load().count { it.gen and 1L == 0L }

    @PublishedApi
    internal fun slot(lease: Long): Slot {
        val all = slots.load()
        val index = indexOf(lease)
        // A lease of 0 is none; no slot lends it.
        if (lease == OVER || index >= all.size) throw LentTopicAfterScope()
        val slot = all[index]
        if (slot.gen != lease ushr INDEX_BITS) throw LentTopicAfterScope()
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

    @PublishedApi
    internal companion object {
        @PublishedApi internal const val INDEX_BITS = 20
        private const val INDEX_MASK = (1L shl INDEX_BITS) - 1
        private const val LOW_32 = 0xFFFF_FFFFL
        private const val FIRST_SLOTS = 16

        /** No lease. No lease is ever this: a lending's generation is at least two. */
        @PublishedApi internal const val OVER = 0L
    }
}

/** The process's one table of lent topics. Tests make a [LeaseTable] of their own. */
@PublishedApi
internal object LentTopics : LeaseTable()

/** A million topics are lent at once: they are not ending. */
class TooManyLentTopics internal constructor() : IllegalStateException()

/**
 * One level of a lent topic, read in place as a [CharSequence]: nothing is copied. Made once, then pointed at a level of each message
 * ([LentTopicName.levelAt]); every read checks the lease, so a use after the block ends throws [LentTopicAfterScope]. A byte that
 * is not ASCII reads as U+FFFD (so it is no digit and no name); [toString] decodes the UTF-8, and makes the string.
 */
@MqttCodecInternals
class TopicLevelText : CharSequence {
    private var lease = 0L
    private var start = 0
    private var size = 0

    internal fun point(
        lease: Long,
        start: Int,
        size: Int,
    ) {
        this.lease = lease
        this.start = start
        this.size = size
    }

    override val length: Int get() = size

    override fun get(index: Int): Char {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index $index of $size")
        val b = LentTopics.read(lease) { s -> s.bytes[s.at + start + index] }.toInt()
        return if (b >= 0) b.toChar() else '\uFFFD'
    }

    override fun subSequence(
        startIndex: Int,
        endIndex: Int,
    ): CharSequence = toString().subSequence(startIndex, endIndex)

    override fun toString(): String =
        LentTopics.read(lease) { s ->
            TopicBytes.decode(s.bytes, s.at + start, size, (0 until size).all { s.bytes[s.at + start + it] >= 0 })
        }
}
