package com.ditchoom.mqtt

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.text.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor

/** Every failure of this module, and the one sealed root of them. */
@OptIn(ProtocolAuthor::class)
sealed interface MqttCoreFailure : Failure

/** The topic was refused: [problem] says which rule its bytes broke. Not what the broker holds but what the caller wrote: the call is wrong. */
class InvalidTopic(
    val problem: TopicProblem,
) : MqttCoreFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/InvalidTopic(problem=$problem)"
}

/** [InvalidTopic] thrown, by [TopicName.of] and [TopicFilter.of], which are for literals and tests; everything else returns it. */
class InvalidTopicException(
    val problem: TopicProblem,
) : IllegalArgumentException() {
    override val message: String get() = "not a valid topic: $problem"
}

/**
 * A validated topic: a [TopicName] (no wildcards) or a [TopicFilter] (wildcards as whole levels). A topic is the text the
 * caller gave, checked once (UTF-8 encodability, length, U+0000, wildcards) when it is made: a value that exists is valid.
 * It holds a [String], not bytes: a topic a connection sends is encoded straight into the outgoing bytes when they are
 * written, and a filter a connection routes by is encoded once, into the connection's memory, when it subscribes
 * ([EncodedTopic]).
 */
sealed interface Topic {
    /** The size of the topic's UTF-8 encoding, 1..65535. */
    val utf8Length: Int

    /** Whether this topic's text begins with [prefix]'s. */
    fun startsWith(prefix: Topic): Boolean

    /** Encodes the UTF-8 bytes to [out] at its position; this topic is unchanged. */
    fun writeUtf8To(out: WriteBuffer)

    /** The text. */
    fun toCharSequence(): CharSequence

    override fun toString(): String
}

/** A topic name (§4.7): no wildcards. */
class TopicName internal constructor(
    private val text: String,
    override val utf8Length: Int,
    internal val hash: Int,
    internal val ascii: Boolean,
) : Topic {
    override fun startsWith(prefix: Topic): Boolean = text.startsWith(prefix.toString())

    override fun writeUtf8To(out: WriteBuffer) {
        out.writeText(text, Charset.UTF8)
    }

    override fun toCharSequence(): CharSequence = text

    override fun toString(): String = text

    override fun equals(other: Any?): Boolean = other is TopicName && hash == other.hash && text == other.text

    override fun hashCode(): Int = hash

    companion object {
        /** The name [text], or why it is not one. */
        fun parse(text: String): Outcome<TopicName, InvalidTopic> = fromText(text, filter = false).let(::named)

        /** The name [text]; only for literals and tests. @throws InvalidTopicException when it is not a topic name. */
        fun of(text: String): TopicName =
            when (val made = fromText(text, filter = false)) {
                is Made.Ok -> TopicName(text, made.size, made.hash, made.ascii)
                is Made.No -> throw InvalidTopicException(made.problem)
            }

        /** The name in the [length] bytes at [at] of [source], as text: [source] is unchanged. */
        fun parse(
            source: ReadBuffer,
            at: Int,
            length: Int,
        ): Outcome<TopicName, InvalidTopic> {
            val scan = TopicBytes.scan(source, at, length, filter = false)
            if (!TopicBytes.isValid(scan)) return Outcome.failed(InvalidTopic(TopicBytes.problem(scan)))
            val ascii = TopicBytes.ascii(scan)
            return Outcome.ok(TopicName(TopicBytes.decode(source, at, length, ascii), length, TopicBytes.hash(scan), ascii))
        }

        /**
         * Runs [block] with the name in the [length] bytes at [at] of [buffer], as a view of those bytes: nothing is
         * copied and nothing is allocated. Validated first; a refused name runs [invalid] instead.
         *
         * The view is valid only inside [block]: every use of it afterwards, however it got out, throws
         * [LentTopicAfterScope] (see [LentTopicName]). [buffer]'s position and limit are not touched.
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
            val lent = LentTopicName.lend(buffer, at, length)
            try {
                return block(lent)
            } finally {
                LentTopicName.end(lent)
            }
        }

        private fun named(made: Made): Outcome<TopicName, InvalidTopic> =
            when (made) {
                is Made.Ok -> Outcome.ok(TopicName(made.text, made.size, made.hash, made.ascii))
                is Made.No -> Outcome.failed(InvalidTopic(made.problem))
            }
    }
}

/**
 * A topic filter (§4.7.1): `+` and `#` only as whole levels, `#` only last. The text the subscriber gave; to route by it,
 * a connection encodes it once ([EncodedTopic.encode]) and matches received bytes against those.
 */
class TopicFilter internal constructor(
    private val text: String,
    override val utf8Length: Int,
    internal val hash: Int,
    internal val ascii: Boolean,
) : Topic {
    /** Whether this filter matches [name] (§4.7); a wildcard first level never matches a `$` name (§4.7.2). Allocation-free. */
    fun matches(name: TopicName): Boolean = TopicBytes.matchesText(text, name.toString())

    /** Whether this is a shared subscription (`$share/group/filter`, 5.0 §4.8.2). */
    val isShared: Boolean get() = text.startsWith(SHARE)

    /**
     * What a shared subscription matches by: the filter after `$share/group/`; this filter itself when it is not shared
     * (or names no filter after the group). Allocates once: call it at subscribe time, not per message.
     */
    fun withoutShare(): TopicFilter {
        if (!isShared) return this
        val slash = text.indexOf('/', SHARE.length)
        if (slash < 0 || slash + 1 >= text.length) return this
        return of(text.substring(slash + 1))
    }

    override fun startsWith(prefix: Topic): Boolean = text.startsWith(prefix.toString())

    override fun writeUtf8To(out: WriteBuffer) {
        out.writeText(text, Charset.UTF8)
    }

    override fun toCharSequence(): CharSequence = text

    override fun toString(): String = text

    override fun equals(other: Any?): Boolean = other is TopicFilter && hash == other.hash && text == other.text

    override fun hashCode(): Int = hash

    companion object {
        /** The filter [text], or why it is not one. */
        fun parse(text: String): Outcome<TopicFilter, InvalidTopic> =
            when (val made = fromText(text, filter = true)) {
                is Made.Ok -> Outcome.ok(TopicFilter(text, made.size, made.hash, made.ascii))
                is Made.No -> Outcome.failed(InvalidTopic(made.problem))
            }

        /** The filter [text]; only for literals and tests. @throws InvalidTopicException when it is not a topic filter. */
        fun of(text: String): TopicFilter =
            when (val made = fromText(text, filter = true)) {
                is Made.Ok -> TopicFilter(text, made.size, made.hash, made.ascii)
                is Made.No -> throw InvalidTopicException(made.problem)
            }

        /** The filter in the [length] bytes at [at] of [source], as text: [source] is unchanged. */
        fun parse(
            source: ReadBuffer,
            at: Int,
            length: Int,
        ): Outcome<TopicFilter, InvalidTopic> {
            val scan = TopicBytes.scan(source, at, length, filter = true)
            if (!TopicBytes.isValid(scan)) return Outcome.failed(InvalidTopic(TopicBytes.problem(scan)))
            val ascii = TopicBytes.ascii(scan)
            return Outcome.ok(TopicFilter(TopicBytes.decode(source, at, length, ascii), length, TopicBytes.hash(scan), ascii))
        }
    }
}

private const val SHARE = "\$share/"

private sealed interface Made {
    class Ok(
        val text: String,
        val size: Int,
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
    val scan = TopicBytes.scanText(text, filter)
    if (!TopicBytes.isValid(scan)) return Made.No(TopicBytes.problem(scan))
    return Made.Ok(text, TopicBytes.utf8SizeOf(text), TopicBytes.hash(scan), TopicBytes.ascii(scan))
}
