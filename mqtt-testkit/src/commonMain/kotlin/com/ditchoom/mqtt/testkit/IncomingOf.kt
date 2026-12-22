package com.ditchoom.mqtt.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.Incoming
import com.ditchoom.mqtt.client.Unreadable
import com.ditchoom.mqtt.client.UndecodablePayload
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * An [Incoming] that delivers [messages] in order and then ends as if its reader had left ([End.WeFinished]): test a handler
 * without a broker.
 *
 * ```
 * val handler = Handler()
 * handler.run(incomingOf(Reading(21.5f), Reading(22f)))
 * ```
 */
public fun <T> incomingOf(
    vararg messages: T,
    granted: QoS = QoS.AtLeastOnce,
): Incoming<T> = ScriptedIncoming(granted, messages.map { Scripted.Message(it) })

/** As above with unreadable messages between the readable ones: `incomingOf { message(a); unreadable(payload); message(b) }`. */
public fun <T> incomingOf(
    granted: QoS = QoS.AtLeastOnce,
    script: IncomingScript<T>.() -> Unit,
): Incoming<T> = ScriptedIncoming(granted, IncomingScript<T>().apply(script).items)

/** The messages [incomingOf] delivers, in order. */
public class IncomingScript<T> internal constructor() {
    internal val items = ArrayList<Scripted<T>>()

    /** A message that decoded. */
    public fun message(value: T) {
        items += Scripted.Message(value)
    }

    /** A message that did not decode, with the copy of its content the handler would get ([why] defaults to an undecodable payload). */
    public fun unreadable(
        payload: ReadBuffer,
        why: Failure = UndecodablePayload(IllegalArgumentException("scripted as unreadable")),
    ) {
        items += Scripted.Bad(Unreadable.of(why, payload))
    }
}

internal sealed interface Scripted<out T> {
    class Message<T>(
        val value: T,
    ) : Scripted<T>

    class Bad(
        val unreadable: Unreadable,
    ) : Scripted<Nothing>
}

private class ScriptedIncoming<T>(
    override val granted: QoS,
    private val items: List<Scripted<T>>,
) : Incoming<T> {
    // One reader at a time, as on a real subscription: no lock needed.
    private var next = 0
    override var unreadable: Long = 0
        private set

    override suspend fun readEach(each: suspend (T) -> Unit): End =
        readEach({ unreadable += 1 }, each)

    override suspend fun readEach(
        unreadable: suspend (Unreadable) -> Unit,
        each: suspend (T) -> Unit,
    ): End {
        while (next < items.size) {
            when (val item = items[next++]) {
                is Scripted.Message -> each(item.value)
                is Scripted.Bad -> unreadable(item.unreadable)
            }
        }
        return End.WeFinished
    }

    override suspend fun <R> read(block: suspend (T) -> R): Outcome<R> {
        while (next < items.size) {
            when (val item = items[next++]) {
                is Scripted.Message -> return Outcome.ok(block(item.value))
                is Scripted.Bad -> unreadable += 1
            }
        }
        return Outcome.failed(End.WeFinished)
    }
}
