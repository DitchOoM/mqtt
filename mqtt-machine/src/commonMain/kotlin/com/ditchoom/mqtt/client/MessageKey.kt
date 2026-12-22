package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.outcome.End
import kotlin.coroutines.cancellation.CancellationException

/** What a publish is found by later: a [MessageKey], or [None]. */
public sealed interface PublishKey {
    /** The publish was given no key. */
    public object None : PublishKey {
        override fun toString(): String = "PublishKey.None"
    }
}

/**
 * The application's own name for a publish: a few bytes that stay on this device, are kept with the message (in the store too, when the client has
 * one) and find it again in [Mqtt.outgoing], also after a restart, to look at it or take it back. The broker never sees it. Two keys are
 * equal when their bytes are.
 *
 * It is a label, not an identity: two publishes may have the same key, and both are kept, sent and found.
 *
 * **No secrets.** It stands unencrypted beside the message.
 *
 * Use a class of your own with a generated codec:
 * ```
 * @ProtocolMessage
 * data class OrderKey(val shop: Int, val order: Long)
 *
 * mqtt.publish(topic, payload, Confirmed.AtLeastOnce, key = MessageKey.of(OrderKey(7, 4711), OrderKeyCodec))
 * mqtt.outgoing(MessageKey.of(OrderKey(7, 4711), OrderKeyCodec)).forEach { it.takeBack() }
 * ```
 * The same value must give the same bytes, today and in the next version of the application, or nothing is found again. A codec that
 * buffer-codec generates for numbers, enums, text and classes of these does, as long as the class stays as it is: do not change a key
 * class, add another. A codec whose bytes depend on the order of a hash map, on the time or on a library's version (JSON is one of the
 * last kind) does not. The bytes do not say of which type they are, so two key classes of the same layout read as each other: give an application one
 * sealed key type, whose codec writes which case it is.
 */
public class MessageKey private constructor(
    private val content: PlatformBuffer,
) : PublishKey {
    /** The key that is [text] in UTF-8. @throws InvalidMessageKey for a text of more than [MAX_BYTES] bytes. */
    public constructor(text: String) : this(copyOf(text.toReadBuffer()))

    /** How many bytes it has, 0 to [MAX_BYTES]. */
    public val size: Int get() = content.limit()

    /** The value this key was made of, when [codec] reads all of it. */
    public fun <K> read(codec: Decoder<K>): KeyRead<K> {
        val bytes = content.slice()
        return try {
            val value = codec.decode(bytes, DecodeContext.Empty)
            if (bytes.remaining() == 0) KeyRead.Value(value) else KeyRead.Unreadable(End.Threw(BytesLeftOver(bytes.remaining())))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Exception) {
            KeyRead.Unreadable(End.Threw(thrown))
        }
    }

    /** Writes the [size] bytes to [out]. For a store engine. */
    @MqttEngineApi
    public fun writeTo(out: WriteBuffer) {
        for (i in 0 until size) out.writeByte(content[i])
    }

    override fun equals(other: Any?): Boolean =
        other is MessageKey && other.size == size && (0 until size).all { content[it] == other.content[it] }

    override fun hashCode(): Int {
        var hash = 0
        for (i in 0 until size) hash = 31 * hash + content[i]
        return hash
    }

    /** Its size: the content is the application's. */
    override fun toString(): String = "MessageKey($size B)"

    public companion object {
        /** A key has at most this many bytes. */
        public const val MAX_BYTES: Int = 256

        /**
         * The key that is [value] in the bytes [codec] gives it. It is read back and encoded once more: a codec that does not give the same
         * bytes for what it read is refused here, not when nothing is found later.
         *
         * @throws InvalidMessageKey for more than [MAX_BYTES] bytes, a codec that throws, and one whose bytes are not stable.
         */
        public fun <K> of(
            value: K,
            codec: Codec<K>,
        ): MessageKey {
            val key = MessageKey(encoded(value, codec))
            val again =
                when (val read = key.read(codec)) {
                    is KeyRead.Value -> MessageKey(encoded(read.value, codec))
                    is KeyRead.Unreadable -> throw InvalidMessageKey(KeyProblem.NotReadBack(read.why.cause))
                }
            if (again != key) throw InvalidMessageKey(KeyProblem.NotTheSameBytes)
            return key
        }

        /** The key whose [size] bytes are next in [from]. For a store engine, of what [writeTo] wrote. */
        @MqttEngineApi
        public fun readFrom(
            from: ReadBuffer,
            size: Int,
        ): MessageKey {
            if (size !in 0..MAX_BYTES) throw InvalidMessageKey(KeyProblem.TooLong)
            val content = BufferFactory.managed().allocate(size.bytes)
            repeat(size) { content.writeByte(from.readByte()) }
            content.resetForRead()
            return MessageKey(content)
        }

        private fun copyOf(source: ReadBuffer): PlatformBuffer {
            if (source.remaining() > MAX_BYTES) throw InvalidMessageKey(KeyProblem.TooLong)
            val content = BufferFactory.managed().allocate(source.remaining().bytes)
            content.write(source)
            content.resetForRead()
            return content
        }

        private fun <K> encoded(
            value: K,
            codec: Codec<K>,
        ): PlatformBuffer {
            if (codec.wireSize(value, EncodeContext.Empty).min.inWholeBytes > MAX_BYTES) throw InvalidMessageKey(KeyProblem.TooLong)
            val content = BufferFactory.managed().allocate(MAX_BYTES.bytes)
            try {
                codec.encode(content, value, EncodeContext.Empty)
            } catch (_: BufferOverflowException) {
                throw InvalidMessageKey(KeyProblem.TooLong)
            } catch (thrown: Exception) {
                throw InvalidMessageKey(KeyProblem.NotEncoded(thrown))
            }
            content.resetForRead()
            return copyOf(content)
        }
    }
}

/** What [MessageKey.read] found. */
public sealed interface KeyRead<out K> {
    public class Value<out K> internal constructor(
        public val value: K,
    ) : KeyRead<K> {
        override fun toString(): String = "KeyRead.Value"
    }

    /** The codec does not understand these bytes: a key of another type, or of a class that has changed since. */
    public class Unreadable internal constructor(
        public val why: End.Threw,
    ) : KeyRead<Nothing> {
        override fun toString(): String = "KeyRead.Unreadable($why)"
    }
}

/** Why a [MessageKey] cannot be made. */
public sealed interface KeyProblem {
    /** More than [MessageKey.MAX_BYTES] bytes. */
    public object TooLong : KeyProblem {
        override fun toString(): String = "more than ${MessageKey.MAX_BYTES} bytes"
    }

    /** What the codec read back encodes to other bytes, so the key would not be found again. */
    public object NotTheSameBytes : KeyProblem {
        override fun toString(): String = "the codec gives other bytes for the value it read back"
    }

    /** The codec did not read its own bytes. */
    public class NotReadBack(
        public val cause: Throwable,
    ) : KeyProblem {
        override fun toString(): String = "the codec does not read what it wrote: $cause"
    }

    /** The codec threw. */
    public class NotEncoded(
        public val cause: Throwable,
    ) : KeyProblem {
        override fun toString(): String = "the codec threw: $cause"
    }
}

/** [MessageKey] was given what cannot be a key: a mistake in the program, whatever the message. */
public class InvalidMessageKey(
    public val problem: KeyProblem,
) : IllegalArgumentException() {
    override val message: String get() = "no message key: $problem"
}

/** A codec read less than the key: [bytes] were left. */
internal class BytesLeftOver(
    val bytes: Int,
) : IllegalArgumentException() {
    override val message: String get() = "$bytes bytes were left over"
}
