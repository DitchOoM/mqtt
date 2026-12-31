package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.coroutines.cancellation.CancellationException

/**
 * The messages of one subscription, decoded into [T]: what a handler is written against, and what a test hands it without a broker
 * ([com.ditchoom.mqtt.testkit.incomingOf]). A message that does not decode is an [Unreadable]; it never ends the subscription.
 */
public interface Incoming<out T> {
    /** The QoS the broker granted this subscription. */
    public val granted: QoS

    /** Messages that did not decode and that no handler took: counted, never silently dropped. */
    public val unreadable: Long

    /**
     * The small member `readEach { }` is written over: [sink] gets every message until the subscription ends, an unreadable message is
     * counted ([unreadable]) and acknowledged. A sink is one object for the whole reading, so a message costs no object (a `suspend`
     * lambda passed through an interface is one object for each call of it).
     */
    @MqttGeneratedApi
    public suspend fun collect(sink: MessageSink<T>): End

    /** As above, and each unreadable message goes to [unreadable]. */
    @MqttGeneratedApi
    public suspend fun collect(
        unreadable: UnreadableSink,
        sink: MessageSink<T>,
    ): End

    /** The first message that decodes, run through [block]; unreadable ones before it are counted. Failed with the end when it comes first. */
    public suspend fun <R> read(block: suspend (T) -> R): Outcome<R, Failure>
}

/** Where [Incoming.collect] puts each message. Written by [readEach]; a test double or a real subscription calls it. */
public fun interface MessageSink<in T> {
    public suspend fun take(message: T)
}

/** Where [Incoming.collect] puts each message that did not decode. */
public fun interface UnreadableSink {
    public suspend fun take(unreadable: Unreadable)
}

/**
 * Reads every message until the subscription ends; an unreadable message is counted ([Incoming.unreadable]) and acknowledged. Inline: the
 * block is not an object made for each message.
 */
@OptIn(MqttGeneratedApi::class)
public suspend inline fun <T> Incoming<T>.readEach(crossinline each: suspend (T) -> Unit): End = collect(MessageSink { each(it) })

/** As above, and each unreadable message goes to [unreadable]. */
@OptIn(MqttGeneratedApi::class)
public suspend inline fun <T> Incoming<T>.readEach(
    crossinline unreadable: suspend (Unreadable) -> Unit,
    crossinline each: suspend (T) -> Unit,
): End = collect(UnreadableSink { unreadable(it) }, MessageSink { each(it) })

/** [this] subscription's messages, each decoded by [decode] (which throws for a payload that is not a message). */
public fun <T> MqttSubscription.incoming(decode: (ReadBuffer) -> T): Incoming<T> = SubscriptionIncoming(this, decode)

@OptIn(MqttGeneratedApi::class)
private class SubscriptionIncoming<T>(
    private val subscription: MqttSubscription,
    private val decode: (ReadBuffer) -> T,
) : Incoming<T> {
    override val granted: QoS get() = subscription.granted
    override val unreadable: Long get() = subscription.unreadable

    override suspend fun collect(sink: MessageSink<T>): End = subscription.readEach(decode) { sink.take(it) }

    override suspend fun collect(
        unreadable: UnreadableSink,
        sink: MessageSink<T>,
    ): End = subscription.readEach(decode, { unreadable.take(it) }) { sink.take(it) }

    override suspend fun <R> read(block: suspend (T) -> R): Outcome<R, Failure> {
        while (true) {
            val got =
                subscription.read { message ->
                    try {
                        Decoded.Value(decode(message.payload))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (thrown: Throwable) {
                        subscription.countUnreadable()
                        Decoded.Bad
                    }
                }
            val decoded = got.fold({ it }, { return Outcome.failed(it) })
            if (decoded is Decoded.Value) return Outcome.ok(block(decoded.value))
        }
    }

    private sealed interface Decoded<out T> {
        class Value<T>(
            val value: T,
        ) : Decoded<T>

        object Bad : Decoded<Nothing>
    }
}
