package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.outcome.End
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

    /** Reads every message until the subscription ends; an unreadable message is counted ([unreadable]) and acknowledged. */
    public suspend fun readEach(each: suspend (T) -> Unit): End

    /** As above, and each unreadable message goes to [unreadable]. */
    public suspend fun readEach(
        unreadable: suspend (Unreadable) -> Unit,
        each: suspend (T) -> Unit,
    ): End

    /** The first message that decodes, run through [block]; unreadable ones before it are counted. Failed with the end when it comes first. */
    public suspend fun <R> read(block: suspend (T) -> R): Outcome<R>
}

/** [this] subscription's messages, each decoded by [decode] (which throws for a payload that is not a message). */
public fun <T> MqttSubscription.incoming(decode: (ReadBuffer) -> T): Incoming<T> = SubscriptionIncoming(this, decode)

private class SubscriptionIncoming<T>(
    private val subscription: MqttSubscription,
    private val decode: (ReadBuffer) -> T,
) : Incoming<T> {
    override val granted: QoS get() = subscription.granted
    override val unreadable: Long get() = subscription.unreadable

    override suspend fun readEach(each: suspend (T) -> Unit): End = subscription.readEach(decode, each = each)

    override suspend fun readEach(
        unreadable: suspend (Unreadable) -> Unit,
        each: suspend (T) -> Unit,
    ): End = subscription.readEach(decode, unreadable, each)

    override suspend fun <R> read(block: suspend (T) -> R): Outcome<R> {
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
