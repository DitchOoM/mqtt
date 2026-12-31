package com.ditchoom.mqtt.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.Incoming
import com.ditchoom.mqtt.client.IncomingFrom
import com.ditchoom.mqtt.client.LevelsSink
import com.ditchoom.mqtt.client.MessageSink
import com.ditchoom.mqtt.client.MqttGeneratedApi
import com.ditchoom.mqtt.client.UndecodablePayload
import com.ditchoom.mqtt.client.Unreadable
import com.ditchoom.mqtt.client.UnreadableSink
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

@OptIn(MqttGeneratedApi::class)
private class ScriptedIncoming<T>(
    override val granted: QoS,
    private val items: List<Scripted<T>>,
) : Incoming<T> {
    // One reader at a time, as on a real subscription: no lock needed.
    private var next = 0
    override var unreadable: Long = 0
        private set

    override suspend fun collect(sink: MessageSink<T>): End = collect({ unreadable += 1 }, sink)

    override suspend fun collect(
        unreadable: UnreadableSink,
        sink: MessageSink<T>,
    ): End {
        while (next < items.size) {
            when (val item = items[next++]) {
                is Scripted.Message -> sink.take(item.value)
                is Scripted.Bad -> unreadable.take(item.unreadable)
            }
        }
        return End.WeFinished
    }

    override suspend fun <R> read(block: suspend (T) -> R): Outcome<R, Failure> {
        while (next < items.size) {
            when (val item = items[next++]) {
                is Scripted.Message -> return Outcome.ok(block(item.value))
                is Scripted.Bad -> unreadable += 1
            }
        }
        return Outcome.failed(End.WeFinished)
    }
}

/**
 * An [IncomingFrom] that delivers [messages] (each with the levels of its topic) in order and then ends as if its reader had left: test a
 * handler of `IncomingFrom<Levels, Message>` without a broker.
 *
 * ```
 * handler.run(incomingFromOf(SensorId(7) to Alert("hot"), SensorId(9) to Alert("cold")))
 * ```
 */
public fun <L, T> incomingFromOf(
    vararg messages: Pair<L, T>,
    granted: QoS = QoS.AtLeastOnce,
): IncomingFrom<L, T> = ScriptedIncomingFrom(ScriptedIncoming(granted, messages.map { Scripted.Message(it) }))

/** As above with unreadable messages between the readable ones. */
public fun <L, T> incomingFromOf(
    granted: QoS = QoS.AtLeastOnce,
    script: IncomingScript<Pair<L, T>>.() -> Unit,
): IncomingFrom<L, T> = ScriptedIncomingFrom(ScriptedIncoming(granted, IncomingScript<Pair<L, T>>().apply(script).items))

@OptIn(MqttGeneratedApi::class)
private class ScriptedIncomingFrom<L, T>(
    private val inner: Incoming<Pair<L, T>>,
) : IncomingFrom<L, T> {
    override val granted: QoS get() = inner.granted
    override val unreadable: Long get() = inner.unreadable

    override suspend fun collect(sink: LevelsSink<L, T>): End = inner.collect { sink.take(it.first, it.second) }

    override suspend fun collect(
        unreadable: UnreadableSink,
        sink: LevelsSink<L, T>,
    ): End = inner.collect(unreadable) { sink.take(it.first, it.second) }

    override suspend fun <R> read(block: suspend (L, T) -> R): Outcome<R, Failure> = inner.read { block(it.first, it.second) }
}
