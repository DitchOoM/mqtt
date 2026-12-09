package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.utf8Size
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import kotlin.concurrent.Volatile
import kotlin.jvm.JvmInline

/** The topic was refused: [problem] says which rule its bytes broke. */
class InvalidTopic(
    val problem: TopicProblem,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/InvalidTopic(problem=$problem)"
}

/** [InvalidTopic] thrown, by [TopicName.of] and [TopicFilter.of], which are for literals and tests; everything else returns it. */
class InvalidTopicException(
    val problem: TopicProblem,
) : IllegalArgumentException() {
    override val message: String get() = "not a valid topic: $problem"
}

/**
 * A validated topic, backed by its UTF-8 bytes: a [TopicName] (no wildcards) or a [TopicFilter] (wildcards as whole
 * levels). Validation is one eager pass over the bytes; a value that exists is valid. Equality, hashing, prefix tests
 * and matching all work on the bytes, so no [String] is made unless asked for ([toString], [toCharSequence]).
 */
sealed interface Topic {
    /** The size of the topic's UTF-8 encoding, 1..65535. */
    val utf8Length: Int

    /** Whether this topic's bytes begin with [prefix]'s bytes. */
    fun startsWith(prefix: Topic): Boolean

    /** Copies the UTF-8 bytes to [out] at its position; this topic is unchanged. */
    fun writeUtf8To(out: WriteBuffer)

    /** The text, without decoding when it is all ASCII. Cached after the first call that builds a string. */
    fun toCharSequence(): CharSequence

    override fun toString(): String
}

/**
 * A topic name (§4.7): no wildcards. Owned: it holds its own copy of the bytes, so it lives as long as it is referenced.
 * To read a received one without copying, see [TopicName.lend].
 */
class TopicName internal constructor(
    // Read only by absolute index; its position is never used.
    internal val utf8: ReadBuffer,
    internal val hash: Int,
    internal val ascii: Boolean,
) : Topic {
    override val utf8Length: Int get() = utf8.limit()

    @Volatile private var text: String? = null

    override fun startsWith(prefix: Topic): Boolean = TopicBytes.startsWith(utf8, 0, utf8Length, prefix.bytes(), 0, prefix.utf8Length)

    override fun writeUtf8To(out: WriteBuffer) = out.write(utf8, 0, utf8Length)

    override fun toCharSequence(): CharSequence = text ?: if (ascii) AsciiChars(utf8, utf8Length) else toString()

    override fun toString(): String = text ?: decode(utf8, utf8Length, ascii).also { text = it }

    override fun equals(other: Any?): Boolean =
        other is TopicName && hash == other.hash && utf8Length == other.utf8Length && sameBytes(utf8, other.utf8)

    override fun hashCode(): Int = hash

    companion object {
        /** The name [text], or why it is not one. */
        fun parse(text: String): Outcome<TopicName> = fromText(text, filter = false).let(::named)

        /** The name [text]; only for literals and tests. @throws InvalidTopicException when it is not a topic name. */
        fun of(text: String): TopicName =
            when (val made = fromText(text, filter = false)) {
                is Made.Ok -> TopicName(made.bytes, made.hash, made.ascii)
                is Made.No -> throw InvalidTopicException(made.problem)
            }

        /** The name in the [length] bytes at [at] of [source], copied: owned, and [source] is unchanged. */
        fun parse(
            source: ReadBuffer,
            at: Int,
            length: Int,
        ): Outcome<TopicName> {
            val scan = TopicBytes.scan(source, at, length, filter = false)
            if (!TopicBytes.isValid(scan)) return Outcome.failed(InvalidTopic(TopicBytes.problem(scan)))
            return Outcome.ok(TopicName(copyOf(source, at, length), TopicBytes.hash(scan), TopicBytes.ascii(scan)))
        }

        /**
         * Runs [block] with the name in the [length] bytes at [at] of [buffer], as a view of those bytes: nothing is
         * copied and nothing is allocated. Validated first; a refused name runs [invalid] instead.
         *
         * The view is valid only inside [block]. This takes [buffer]'s position and limit window: inside, they bound the
         * name; afterwards the position is at the limit (nothing remains), which is how a view kept past the block
         * fails (IllegalStateException) instead of reading bytes that may be reused.
         */
        inline fun <R> lend(
            buffer: ReadBuffer,
            at: Int,
            length: Int,
            invalid: (TopicProblem) -> R,
            block: (LentTopicName) -> R,
        ): R {
            val scan = TopicBytes.scan(buffer, at, length, filter = false)
            if (!TopicBytes.isValid(scan)) return invalid(TopicBytes.problem(scan))
            val limit = buffer.limit()
            buffer.setLimit(at + length)
            buffer.position(at)
            try {
                return block(LentTopicName(buffer))
            } finally {
                buffer.setLimit(limit)
                buffer.position(limit)
            }
        }

        private fun named(made: Made): Outcome<TopicName> =
            when (made) {
                is Made.Ok -> Outcome.ok(TopicName(made.bytes, made.hash, made.ascii))
                is Made.No -> Outcome.failed(InvalidTopic(made.problem))
            }
    }
}

/**
 * A topic filter (§4.7.1): `+` and `#` only as whole levels, `#` only last. Owned. Matches topic names byte-wise.
 */
class TopicFilter internal constructor(
    internal val utf8: ReadBuffer,
    internal val hash: Int,
    internal val ascii: Boolean,
) : Topic {
    @Volatile private var text: String? = null

    override val utf8Length: Int get() = utf8.limit()

    /** Whether this filter matches [name] (§4.7); a wildcard first level never matches a `$` name (§4.7.2). */
    fun matches(name: TopicName): Boolean = TopicBytes.matches(utf8, 0, utf8Length, name.utf8, 0, name.utf8Length)

    /** Whether this filter matches the lent [name]. Allocation-free. */
    fun matches(name: LentTopicName): Boolean = name.matches(this)

    /**
     * Whether this filter matches the [length] bytes at [at] of [utf8Name], which the caller has already validated as a
     * topic name (a received PUBLISH's, checked while decoding): the router's per-message test. Allocation-free.
     */
    fun matchesValidated(
        utf8Name: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = TopicBytes.matches(utf8, 0, utf8Length, utf8Name, at, length)

    /** Whether this is a shared subscription (`$share/group/filter`, 5.0 §4.8.2). */
    val isShared: Boolean get() = utf8Length > SHARE.length && SHARE.indices.all { utf8[it].toInt() == SHARE[it].code }

    /**
     * What a shared subscription matches by: the filter after `$share/group/`; this filter itself when it is not shared.
     * Allocates once (a view of this filter's bytes); call at subscribe time, not per message.
     */
    fun sharedFilterBytes(): ReadBuffer {
        if (!isShared) return utf8
        var i = SHARE.length
        while (i < utf8Length && utf8[i].toInt() != '/'.code) i++
        return if (i >= utf8Length) utf8 else copyOf(utf8, i + 1, utf8Length - i - 1)
    }

    override fun startsWith(prefix: Topic): Boolean = TopicBytes.startsWith(utf8, 0, utf8Length, prefix.bytes(), 0, prefix.utf8Length)

    override fun writeUtf8To(out: WriteBuffer) = out.write(utf8, 0, utf8Length)

    override fun toCharSequence(): CharSequence = text ?: if (ascii) AsciiChars(utf8, utf8Length) else toString()

    override fun toString(): String = text ?: decode(utf8, utf8Length, ascii).also { text = it }

    override fun equals(other: Any?): Boolean =
        other is TopicFilter && hash == other.hash && utf8Length == other.utf8Length && sameBytes(utf8, other.utf8)

    override fun hashCode(): Int = hash

    companion object {
        /** The filter [text], or why it is not one. */
        fun parse(text: String): Outcome<TopicFilter> =
            when (val made = fromText(text, filter = true)) {
                is Made.Ok -> Outcome.ok(TopicFilter(made.bytes, made.hash, made.ascii))
                is Made.No -> Outcome.failed(InvalidTopic(made.problem))
            }

        /** The filter [text]; only for literals and tests. @throws InvalidTopicException when it is not a topic filter. */
        fun of(text: String): TopicFilter =
            when (val made = fromText(text, filter = true)) {
                is Made.Ok -> TopicFilter(made.bytes, made.hash, made.ascii)
                is Made.No -> throw InvalidTopicException(made.problem)
            }

        /** The filter in the [length] bytes at [at] of [source], copied: owned, and [source] is unchanged. */
        fun parse(
            source: ReadBuffer,
            at: Int,
            length: Int,
        ): Outcome<TopicFilter> {
            val scan = TopicBytes.scan(source, at, length, filter = true)
            if (!TopicBytes.isValid(scan)) return Outcome.failed(InvalidTopic(TopicBytes.problem(scan)))
            return Outcome.ok(TopicFilter(copyOf(source, at, length), TopicBytes.hash(scan), TopicBytes.ascii(scan)))
        }
    }
}

/** A received topic name as a view of the received bytes: no copy, no allocation, valid only inside [TopicName.lend]'s block. */
@JvmInline
value class LentTopicName
    @PublishedApi
    internal constructor(
        private val view: ReadBuffer,
    ) {
        private fun live(): ReadBuffer {
            check(view.remaining() > 0) { "a lent topic is valid only inside the block it was lent to" }
            return view
        }

        val utf8Length: Int get() = live().remaining()

        /** Whether [filter] matches this name (§4.7). */
        fun matches(filter: TopicFilter): Boolean {
            val v = live()
            return TopicBytes.matches(filter.utf8, 0, filter.utf8Length, v, v.position(), v.remaining())
        }

        fun startsWith(prefix: Topic): Boolean {
            val v = live()
            return TopicBytes.startsWith(v, v.position(), v.remaining(), prefix.bytes(), 0, prefix.utf8Length)
        }

        /** The hash an owned [TopicName] of the same bytes has (one more pass). */
        fun hash(): Int {
            val v = live()
            return TopicBytes.hashOf(v, v.position(), v.remaining())
        }

        fun contentEquals(other: TopicName): Boolean {
            val v = live()
            return v.remaining() == other.utf8Length && sameBytesAt(v, v.position(), other.utf8)
        }

        /** An owned copy that outlives the block. */
        fun owned(): TopicName {
            val v = live()
            return TopicName.parse(v, v.position(), v.remaining()).fold({ it }, { error("validated when it was lent") })
        }

        /** The text, as a view of the lent bytes when all ASCII: valid only inside the block. Allocates the view or the string. */
        fun toCharSequence(): CharSequence = toString()

        override fun toString(): String {
            val v = live()
            val ascii = (v.position() until v.limit()).all { v[it] >= 0 }
            return decodeAt(v, v.position(), v.remaining(), ascii)
        }
    }

private const val SHARE = "\$share/"

private fun Topic.bytes(): ReadBuffer =
    when (this) {
        is TopicName -> utf8
        is TopicFilter -> utf8
    }

private class AsciiChars(
    private val bytes: ReadBuffer,
    override val length: Int,
) : CharSequence {
    override fun get(index: Int): Char = bytes[index].toInt().toChar()

    override fun subSequence(
        startIndex: Int,
        endIndex: Int,
    ): CharSequence = toString().substring(startIndex, endIndex)

    override fun toString(): String = decode(bytes, length, ascii = true)
}

private sealed interface Made {
    class Ok(
        val bytes: PlatformBuffer,
        val hash: Int,
        val ascii: Boolean,
    ) : Made

    class No(
        val problem: TopicProblem,
    ) : Made
}

private fun fromText(
    text: String,
    filter: Boolean,
): Made {
    // A lone surrogate has no UTF-8 encoding: refuse it rather than let the encoder substitute for it.
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return Made.No(TopicProblem.IllFormedUtf8)
            i++
        } else if (c.isLowSurrogate()) {
            return Made.No(TopicProblem.IllFormedUtf8)
        }
        i++
    }
    val size = text.utf8Size()
    if (size < 1) return Made.No(TopicProblem.Empty)
    if (size > TopicBytes.MAX_BYTES) return Made.No(TopicProblem.TooLong)
    val bytes = BufferFactory.managed().allocate(size)
    bytes.writeString(text, Charset.UTF8)
    bytes.resetForRead()
    val scan = TopicBytes.scan(bytes, 0, size, filter)
    if (!TopicBytes.isValid(scan)) return Made.No(TopicBytes.problem(scan))
    return Made.Ok(bytes, TopicBytes.hash(scan), TopicBytes.ascii(scan))
}

private fun copyOf(
    source: ReadBuffer,
    at: Int,
    length: Int,
): PlatformBuffer {
    val copy = BufferFactory.managed().allocate(length)
    copy.write(source, at, length)
    copy.resetForRead()
    return copy
}

private fun sameBytes(
    a: ReadBuffer,
    b: ReadBuffer,
): Boolean = sameBytesAt(a, 0, b)

/** Whether [b] (from 0, its limit long) equals the bytes of [a] from [at]; [a]'s length is checked by the caller. */
private fun sameBytesAt(
    a: ReadBuffer,
    at: Int,
    b: ReadBuffer,
): Boolean {
    for (i in 0 until b.limit()) if (a[at + i] != b[i]) return false
    return true
}

private fun decode(
    bytes: ReadBuffer,
    length: Int,
    ascii: Boolean,
): String = decodeAt(bytes, 0, length, ascii)

private fun decodeAt(
    bytes: ReadBuffer,
    at: Int,
    length: Int,
    ascii: Boolean,
): String {
    if (ascii) {
        val chars = CharArray(length)
        for (i in 0 until length) chars[i] = bytes[at + i].toInt().toChar()
        return chars.concatToString()
    }
    // slice() starts at the buffer's position: 0 for an owned topic, the topic's first byte for a lent one.
    return bytes.slice().readString(length, Charset.UTF8)
}
