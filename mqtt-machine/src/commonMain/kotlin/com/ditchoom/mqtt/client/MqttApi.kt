@file:OptIn(com.ditchoom.mqtt.MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicLevelText
import com.ditchoom.mqtt.TopicName
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import kotlin.coroutines.cancellation.CancellationException

/*
 * What a generated MQTT API is written with, and what the code `mqtt-ksp` writes calls. The generated client is `SensorApi(mqtt)`: an
 * interface marked [MqttApi] whose methods say their topic and QoS, and nothing else. The payload of a method is exactly its message.
 */

/** Marks an interface whose methods are written by the build: [Publish], [Subscribe] and [Request]. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class MqttApi

/**
 * A publish to [topic]. Every method says its [qos]: there is no default. `{name}` in the topic is a level the caller passes: a
 * parameter marked [TopicLevel] of that name.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Publish(
    val topic: String,
    val qos: QoS,
)

/**
 * A subscription to [topic] as a block: leaving the block unsubscribes. `{name}` is either a [TopicLevel] parameter (fixed), or a level
 * that comes with each message ([IncomingFrom], matched by name to the properties of its level type). `+` is a level nobody reads.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Subscribe(
    val topic: String,
    val qos: QoS,
)

/** A question and its response (MQTT 5.0): published to [topic], answered on the shared reply subscription. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Request(
    val topic: String,
    val qos: QoS,
)

/** A parameter that is the level `{name}` of the method's topic, `name` being the parameter's own name. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class TopicLevel

/** A topic level that is not the text its type writes: sending refused it, nothing left. Never a thrown exception. */
public class InvalidTopicLevel(
    public val level: String,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/InvalidTopicLevel($level)"
}

/** The codec threw while encoding the message: [cause] says what. Nothing was sent. */
public class EncodingFailed(
    public val cause: Throwable,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/EncodingFailed(${cause::class.simpleName}: ${cause.message})"
}

/** [codec]'s throw, carried out of the queue's write step so that only an encode failure is turned into [EncodingFailed]. */
internal class EncodingFailure(
    override val cause: Throwable,
) : RuntimeException(cause)

/** The value did not fit in the capacity it was given: the caller grows the capacity and encodes again. */
internal class EncodeOverflow(
    override val cause: Throwable,
) : RuntimeException(cause)

/** The first capacity for [size]: exact when exact, else the likely size (at least 1 byte, so that doubling grows). */
internal inline fun initialCapacity(size: WireSize): Int =
    maxOf(
        1,
        size.fold(
            exact = { it.inWholeBytes.toInt() },
            atLeast = { _, likely -> likely.inWholeBytes.toInt() },
            atMost = { _, likely -> likely.inWholeBytes.toInt() },
            between = { _, _, likely -> likely.inWholeBytes.toInt() },
        ),
    )

/**
 * The most payload bytes a message to [topic] can hold under the server's Maximum Packet Size [limit] (0: none, then the protocol's 256 MiB):
 * the smallest header the packet could have is taken away, so a value that fits is never refused here; the exact refusal is the machine's.
 */
internal fun payloadCeiling(
    limit: Long,
    topic: TopicName,
    qos: QoS,
): Int {
    val protocolMaximum = 256L * 1024 * 1024
    if (limit == 0L) return protocolMaximum.toInt()
    val header = 1 + 1 + 2 + topic.utf8Length + (if (qos == QoS.AtMostOnce) 0 else 2)
    return (minOf(limit, protocolMaximum) - header).coerceAtLeast(1L).toInt()
}

internal fun <T> encodeInto(
    codec: Encoder<T>,
    value: T,
    out: WriteBuffer,
) {
    try {
        codec.encode(out, value, EncodeContext.Empty)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (overflow: BufferOverflowException) {
        throw EncodeOverflow(overflow)
    } catch (thrown: Throwable) {
        throw EncodingFailure(thrown)
    }
}

/**
 * The levels of the topic of one received message, as text. [LevelRead] is what a generated reader answers: the value the levels make,
 * or that they are not what the interface says (a message that came on a topic of the filter but not of its types).
 */
public class TopicLevels internal constructor() {
    private var topic: LentTopicName = LentTopicName.Over
    private val text = TopicLevelText()

    internal fun of(topic: LentTopicName): TopicLevels {
        this.topic = topic
        return this
    }

    /** How many levels the topic has. */
    public val count: Int get() = topic.levelCount()

    /**
     * The text of level [index], read in place from the received topic: nothing is copied. The answer is one object, pointed at that
     * level: it is good until the next call to `get`, and only inside the reader (use `toString()` to keep it).
     */
    public operator fun get(index: Int): CharSequence = topic.levelAt(index, text)
}

/**
 * Where a generated reader puts the value its levels make: one box for all the messages of a reading, so that reading the levels of a
 * message makes nothing. The reader answers [found] or [invalid]; what it answered is what [IncomingFrom] acts on.
 */
public class LevelBox<L : Any> internal constructor() {
    internal var value: L? = null // set by found(); read right after the reader said Value

    /** The levels make [levels]. */
    public fun found(levels: L): LevelRead {
        value = levels
        return LevelRead.Value
    }

    /** The levels are not what the interface says: a message that came on a topic of the filter but not of its types. */
    public fun invalid(): LevelRead = LevelRead.Invalid
}

/** What a generated reader says about the levels of a topic. */
public sealed interface LevelRead {
    public object Value : LevelRead

    public object Invalid : LevelRead
}

/** Turns the levels of a topic into the value of the interface: written by the build, once for each level type. */
public fun interface LevelReader<L : Any> {
    public fun read(
        levels: TopicLevels,
        into: LevelBox<L>,
    ): LevelRead
}

/**
 * The messages of one subscription with the levels of each message's topic, decoded into [T]: `readEach { levels, message -> }`. A
 * message whose topic does not read as [Levels] or whose payload does not decode is an [Unreadable] and never ends the subscription.
 */
public interface IncomingFrom<out Levels, out T> {
    /** The QoS the broker granted this subscription. */
    public val granted: QoS

    /** Messages that did not read and that no handler took: counted, never silently dropped. */
    public val unreadable: Long

    /** The small member `readEach { levels, message -> }` is written over (see [Incoming.collect]): every message until the subscription ends. */
    @MqttGeneratedApi
    public suspend fun collect(sink: LevelsSink<Levels, T>): End

    /** As above, and each unreadable message goes to [unreadable]. */
    @MqttGeneratedApi
    public suspend fun collect(
        unreadable: UnreadableSink,
        sink: LevelsSink<Levels, T>,
    ): End

    /** The first message that reads, run through [block]. */
    public suspend fun <R> read(block: suspend (Levels, T) -> R): Outcome<R, Failure>
}

/** Where [IncomingFrom.collect] puts each message with the levels of its topic. */
public fun interface LevelsSink<in Levels, in T> {
    public suspend fun take(
        levels: Levels,
        message: T,
    )
}

/** Reads every message until the subscription ends. Inline: the block is not an object made for each message. */
@OptIn(MqttGeneratedApi::class)
public suspend inline fun <L, T> IncomingFrom<L, T>.readEach(crossinline each: suspend (L, T) -> Unit): End =
    collect(LevelsSink { levels, message -> each(levels, message) })

/** As above, and each unreadable message goes to [unreadable]. */
@OptIn(MqttGeneratedApi::class)
public suspend inline fun <L, T> IncomingFrom<L, T>.readEach(
    crossinline unreadable: suspend (Unreadable) -> Unit,
    crossinline each: suspend (L, T) -> Unit,
): End = collect(UnreadableSink { unreadable(it) }, LevelsSink { levels, message -> each(levels, message) })

/** What [IncomingFrom] is: [this] subscription read with [levels] and [decode]. Called by generated code. */
public fun <L : Any, T> MqttSubscription.incomingFrom(
    levels: LevelReader<L>,
    decode: (ReadBuffer) -> T,
): IncomingFrom<L, T> = SubscriptionIncomingFrom(this, levels, decode)

@OptIn(MqttGeneratedApi::class)
private class SubscriptionIncomingFrom<L : Any, T>(
    private val subscription: MqttSubscription,
    private val levels: LevelReader<L>,
    private val decode: (ReadBuffer) -> T,
) : IncomingFrom<L, T> {
    override val granted: QoS get() = subscription.granted
    override val unreadable: Long get() = subscription.unreadable

    // One reader at a time, as on a subscription: one view of the levels for all of its messages.
    private val topicLevels = TopicLevels()
    private val box = LevelBox<L>()

    override suspend fun collect(sink: LevelsSink<L, T>): End = collect({ subscription.countUnreadable() }, sink)

    override suspend fun collect(
        unreadable: UnreadableSink,
        sink: LevelsSink<L, T>,
    ): End =
        subscription.readEach { message ->
            if (levels.read(topicLevels.of(message.topic), box) !== LevelRead.Value) {
                unreadable.take(Unreadable.of(InvalidTopicLevel("topic"), message.payload))
                return@readEach
            }
            val decoded: T
            try {
                decoded = decode(message.payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Throwable) {
                unreadable.take(Unreadable.of(UndecodablePayload(thrown), message.payload))
                return@readEach
            }
            @Suppress("UNCHECKED_CAST")
            sink.take(box.value as L, decoded)
        }

    override suspend fun <R> read(block: suspend (L, T) -> R): Outcome<R, Failure> {
        while (true) {
            val got =
                subscription.read { message ->
                    if (levels.read(topicLevels.of(message.topic), box) !== LevelRead.Value) {
                        subscription.countUnreadable()
                        Got.Bad
                    } else {
                        try {
                            @Suppress("UNCHECKED_CAST")
                            Got.Message(box.value as L, decode(message.payload))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (thrown: Throwable) {
                            subscription.countUnreadable()
                            Got.Bad
                        }
                    }
                }
            val decoded = got.fold({ it }, { return Outcome.failed(it) })
            if (decoded is Got.Message) return Outcome.ok(block(decoded.levels, decoded.value))
        }
    }

    private sealed interface Got<out L, out T> {
        class Message<L, T>(
            val levels: L,
            val value: T,
        ) : Got<L, T>

        object Bad : Got<Nothing, Nothing>
    }
}

/**
 * [attempt] with the capacity the value needs, and again with a larger one while the codec runs out of room: an exact size once; else the
 * likely size, doubling up to the server's Maximum Packet Size (above it [failed] gets [EncodingAboveServerMaximum], and nothing was queued).
 * A codec that throws gets [EncodingFailed]. [attempt] must queue nothing when it throws [EncodeOverflow] or [EncodingFailure].
 * The doublings are counted, at most [MAX_DOUBLINGS]: a mistake in the ceiling answers, it does not spin.
 */
internal inline fun <T, R> growing(
    core: ClientCore<*, *>,
    topic: TopicName,
    qos: QoS,
    value: T,
    codec: Encoder<T>,
    failed: (Failure) -> R,
    attempt: (capacity: Int) -> R,
): R {
    val size = codec.wireSize(value, EncodeContext.Empty)
    var capacity = initialCapacity(size)
    val limit = core.machines.limitsNow().maximumPacketSize
    val ceiling = payloadCeiling(limit, topic, qos)
    var doublings = 0
    while (true) {
        try {
            return attempt(capacity)
        } catch (failure: EncodingFailure) {
            return failed(EncodingFailed(failure.cause))
        } catch (overflow: EncodeOverflow) {
            // An exact size that was too small is the codec's mistake; a guess that was too small is ours: grow it.
            if (size.isExact) return failed(EncodingFailed(overflow.cause))
            if (capacity >= ceiling || doublings >= MAX_DOUBLINGS) return failed(EncodingAboveServerMaximum(limit, ceiling))
            capacity = if (capacity > ceiling / 2) ceiling else capacity * 2
            doublings++
        }
    }
}

/** A capacity that starts at 1 and doubles reaches Int.MAX_VALUE in 31 steps: the loop never needs more. */
internal const val MAX_DOUBLINGS = 31
