package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.text.writeString

/**
 * A topic's UTF-8 bytes, made once in a connection's memory, for byte-wise routing: a subscription's filter is encoded
 * when it subscribes and every received topic is compared against those bytes, so nothing is encoded (or copied) per
 * message. Owned: whoever made it closes it, which gives the memory back; use after [close] is a bug and reads nothing
 * sensible.
 */
class EncodedTopic private constructor(
    internal val utf8: PlatformBuffer,
    /** The size of the encoding, 1..65535. */
    val utf8Length: Int,
    internal val hash: Int,
) : AutoCloseable {
    private var closed = false

    /** Whether this, as a filter, matches the topic name that is the [length] bytes at [at] of [utf8Name], already validated (§4.7). */
    fun matchesValidated(
        utf8Name: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = TopicBytes.matches(utf8, 0, utf8Length, utf8Name, at, length)

    /** Whether this, as a filter, matches [name] (§4.7). */
    fun matches(name: EncodedTopic): Boolean = TopicBytes.matches(utf8, 0, utf8Length, name.utf8, 0, name.utf8Length)

    /** Whether these bytes are the [length] bytes at [at] of [source]. */
    @MqttCodecInternals
    fun contentEquals(
        source: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = length == utf8Length && sameBytesAt(source, at, utf8, length)

    /** The text. Allocates the string: for reports and tests, not for routing. */
    fun text(): String = TopicBytes.decode(utf8, 0, utf8Length, (0 until utf8Length).all { utf8[it] >= 0 })

    /** Gives the memory back. Once. */
    override fun close() {
        if (closed) return
        closed = true
        utf8.freeNativeMemory()
    }

    /** The hash of the UTF-8 bytes: the hash a [TopicName] of the same text, and [LentTopicName.hash] of the same bytes, have. */
    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean =
        other is EncodedTopic && hash == other.hash && utf8Length == other.utf8Length && sameBytesAt(utf8, 0, other.utf8, utf8Length)

    override fun toString(): String = "EncodedTopic($utf8Length B)"

    companion object {
        /** [topic]'s UTF-8, made in the memory in scope. The caller closes it. */
        context(memory: BufferFactory)
        fun encode(topic: Topic): EncodedTopic {
            val bytes = memory.allocate(topic.utf8Length.bytes)
            bytes.writeString(topic.toString(), Charset.UTF8)
            bytes.resetForRead()
            val scan = TopicBytes.scan(bytes, 0, topic.utf8Length, filter = topic is TopicFilter)
            return EncodedTopic(bytes, topic.utf8Length, TopicBytes.hash(scan))
        }

        /**
         * The [length] bytes at [at] of [source], already validated as a topic, copied into the memory in scope. The caller
         * closes it. [source] is unchanged.
         */
        @MqttCodecInternals
        context(memory: BufferFactory)
        fun copyOf(
            source: ReadBuffer,
            at: Int,
            length: Int,
        ): EncodedTopic {
            val bytes = memory.allocate(length.bytes)
            bytes.write(source, at, length)
            bytes.resetForRead()
            return EncodedTopic(bytes, length, TopicBytes.hashOf(bytes, 0, length))
        }
    }
}

/** Whether the [length] bytes of [b] (from 0) equal the bytes of [a] from [at]. */
internal fun sameBytesAt(
    a: ReadBuffer,
    at: Int,
    b: ReadBuffer,
    length: Int,
): Boolean {
    for (i in 0 until length) if (a[at + i] != b[i]) return false
    return true
}
