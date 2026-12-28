package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import kotlin.coroutines.cancellation.CancellationException

/**
 * A message whose content did not decode. [bytes] is a copy in garbage-collected memory: it may be kept, and it is made only because
 * decoding failed. It holds at most [CAP] bytes ([size] says the full size when it was cut). [toString] never prints the content.
 */
public class Unreadable internal constructor(
    public val why: Failure,
    public val bytes: ReadBuffer,
    public val size: Int,
) {
    override fun toString(): String = "Unreadable($why, ${bytes.remaining()} of $size B)"

    public companion object {
        /** The most bytes of a message an [Unreadable] keeps: 64 KB. */
        public const val CAP: Int = 64 * 1024

        /** The copy of [payload] (position to limit, not moved) as an [Unreadable] for [why]; at most [CAP] bytes of it are copied. */
        public fun of(
            why: Failure,
            payload: ReadBuffer,
        ): Unreadable {
            val size = payload.remaining()
            return Unreadable(why, managedCopy(payload, minOf(size, CAP)), size)
        }
    }
}

/** The first [length] bytes of [source] from its position, which does not move, in garbage-collected memory: what an application may keep. */
internal fun managedCopy(
    source: ReadBuffer,
    length: Int = source.remaining(),
): ReadBuffer {
    val start = source.position()
    val copy = BufferFactory.managed().allocate(length.bytes)
    for (i in 0 until length) copy.writeByte(source[start + i])
    copy.resetForRead()
    return copy
}

/** The payload could not be decoded by the decoder the caller gave: [cause] is what it threw. */
public class UndecodablePayload(
    public val cause: Throwable,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.peerBroken

    override fun toString(): String = "Failure/Mqtt/UndecodablePayload(${cause::class.simpleName}: ${cause.message})"
}

/**
 * Reads every message, decoded by [decode], until the subscription ends. A message that does not decode (that is, [decode] throws) does
 * not end the subscription: its content is handed to [unreadable] as an [Unreadable] and it is acknowledged like any other message, so
 * the broker does not send it again. Without [unreadable] each one is counted ([MqttSubscription.unreadable]).
 */
public suspend inline fun <T> MqttSubscription.readEach(
    crossinline decode: (ReadBuffer) -> T,
    crossinline unreadable: suspend (Unreadable) -> Unit,
    crossinline each: suspend (T) -> Unit,
): End =
    readEach { message ->
        val decoded: T
        try {
            decoded = decode(message.payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            unreadable(Unreadable.of(UndecodablePayload(thrown), message.payload))
            return@readEach
        }
        each(decoded)
    }

/** What [readEach] does with an unreadable message when the caller gave no handler: count it on the subscription. */
@PublishedApi
internal fun MqttSubscription.countUnreadable() {
    (this as? Route)?.countUnreadable()
}

/** As above, and each message that does not decode is counted ([MqttSubscription.unreadable]). */
public suspend inline fun <T> MqttSubscription.readEach(
    crossinline decode: (ReadBuffer) -> T,
    crossinline each: suspend (T) -> Unit,
): End = readEach(decode, { countUnreadable() }, each)
