package com.ditchoom.mqtt

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.machine.InboundView
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.HandlerFailed
import com.ditchoom.sansio.call.ReceiveStream
import com.ditchoom.sansio.call.Received
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * One inbound PUBLISH, lent to a handler: valid only until the handler returns. Nothing is copied: [payload] and
 * [withTopic] are views of the received bytes. One instance per subscription, reused for every message.
 */
public class MqttMessage internal constructor() {
    @PublishedApi internal var packet: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    @PublishedApi internal var topicAt: Int = 0

    @PublishedApi internal var topicLength: Int = 0
    private var payloadAt = 0
    private var end = 0
    private var flags = 0

    public val qos: QoS
        get() =
            when ((flags ushr 1) and 0b11) {
                0 -> QoS.AtMostOnce
                1 -> QoS.AtLeastOnce
                else -> QoS.ExactlyOnce
            }

    public val retain: Retain get() = if (flags and 1 != 0) Retain.Retained else Retain.NotRetained

    /** The server sent it again (DUP): an earlier delivery may have been handled before the link was lost. */
    public val duplicate: Boolean get() = flags and 0b1000 != 0

    /** The application payload, position to limit. Each read of this property starts it again at the payload's first byte. */
    public val payload: ReadBuffer
        get() {
            packet.setLimit(end)
            packet.position(payloadAt)
            return packet
        }

    /** The topic name. Allocates the string. */
    public fun topic(): String = withTopic { it.readString(it.remaining()) }

    /** Runs [block] with the topic name's UTF-8 bytes, position to limit. Allocates nothing. */
    public inline fun <R> withTopic(block: (ReadBuffer) -> R): R {
        val buffer = packet
        buffer.setLimit(topicAt + topicLength)
        buffer.position(topicAt)
        return block(buffer)
    }

    internal fun bind(
        bytes: ReadBuffer,
        layout: InboundView,
    ) {
        val start = bytes.position()
        packet = bytes
        topicAt = start + layout.topicOffset
        topicLength = layout.topicLength
        payloadAt = start + layout.payloadOffset
        end = bytes.limit()
        flags = layout.flags
    }

    internal fun unbind() {
        packet = ReadBuffer.EMPTY_BUFFER
    }

    override fun toString(): String = "MqttMessage($qos, $retain, topic=$topicLength B, payload=${end - payloadAt} B)"
}

/**
 * A live subscription: the messages its filter matches, in arrival order, until it ends. QoS 1/2 messages are
 * acknowledged after their handler returns, in arrival order: a handler may finish out of order, a stuck one holds the
 * acknowledgements of later messages only (no default timeout; see [MqttSubscribe.handlerBound]). A handler that throws
 * gets its message acknowledged with a failure (5.0: 0x80; 3.1.1: a plain acknowledgement), reported on
 * [Mqtt.handlerFailures], not redelivered. A link lost while a handler runs means the server redelivers.
 *
 * One receiver at a time. There is no `Flow` here; to have one: `flow { subscription.receiveEach { emit(it.payload…) } }`.
 */
public interface MqttSubscription<out C> : ReceiveStream<MqttMessage, C> {
    /** The filter as subscribed. */
    public val filter: String

    /** QoS 0 messages dropped because [MqttSubscribe.atMostOnceQueue] was full. */
    public val dropped: Long

    /** Sends UNSUBSCRIBE and ends this stream ([End.ByUs.Finished]); messages still queued are acknowledged unhandled. */
    public suspend fun unsubscribe(): CallResult<Unit, SubscribeFailure>
}

/** A second [receiveEach] or [receive] on a subscription while one runs. */
public class AlreadyReceiving(
    public val filter: String,
) : IllegalStateException() {
    override val message: String get() = "one receiver at a time on $filter"
}

/**
 * One inbound PUBLISH on its way to its handlers: the kept bytes, its place in the ordered ring, and how many handlers
 * still hold it. When several subscriptions match, the first gets this record and the others a share with a slice of
 * their own. Pooled.
 */
internal class Delivery : Pooled {
    override var nextFree: Pooled? = null
    lateinit var kept: Kept
    var seq: Seq = Seq(0)
    var ordered: Boolean = false
    var layout: InboundView = InboundView(0)
    var epoch: Int = 0

    /** This entry's own view of the packet, from its first byte. */
    var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var primary: Delivery = this
    val pending = AtomicInt(0)
    val abandoned = AtomicInt(0)
}

/** One subscription's registration: its filter's bytes for matching on the lane, and the hand-off to its handler. */
internal class Route<C>(
    private val core: ClientCore<C>,
    internal val request: MqttSubscribe,
    capacity: Int,
) : MqttSubscription<C> {
    private val match: ReadBuffer = matchingFilter(request.filter).toReadBuffer()
    private val matchLength = match.remaining()
    internal val handoff = Handoff<Delivery>(capacity)
    private val message = MqttMessage()
    private val atMostOnceQueued = AtomicInt(0)
    private val droppedCount = AtomicLong(0)
    private val flow = MutableStateFlow<StreamState<C>>(StreamState.Open)

    /** Pending (SUBSCRIBE in flight) or Active (granted). Lane writes. */
    internal var stage: Int = PENDING

    override val filter: String get() = request.filter
    override val dropped: Long get() = droppedCount.load()
    override val state: StateFlow<StreamState<C>> = flow.asStateFlow()

    /** Lane: whether this route's filter matches the topic at [at], [length] bytes of [bytes]. */
    fun matches(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = TopicMatch.matches(match, matchLength, bytes, at, length)

    /** Lane: queues [d]; false when it cannot be taken (QoS 0 past its bound, or ended). */
    fun offer(d: Delivery): Boolean {
        if (!d.primary.ordered) {
            if (atMostOnceQueued.load() >= request.atMostOnceQueue) {
                droppedCount.addAndFetch(1)
                return false
            }
            atMostOnceQueued.addAndFetch(1)
            if (!handoff.offer(d)) {
                atMostOnceQueued.addAndFetch(-1)
                return false
            }
        } else if (!handoff.offer(d)) {
            return false
        }
        // Ended from another thread (a caller that left) as this landed: that end's drain may have looked first.
        if (handoff.endedWith() != null) drainIfIdle()
        return true
    }

    /** Ends the stream with [end] (the first end stands) and acknowledges what is still queued, unhandled. Any thread. */
    fun end(end: End<C>) {
        if (!handoff.end(end)) return
        flow.value = StreamState.Ended(end)
        drainIfIdle()
    }

    override suspend fun receiveEach(each: FlowCollector<MqttMessage>): End<C> {
        if (!handoff.claim()) throw AlreadyReceiving(filter)
        try {
            while (true) {
                val d = handoff.take() ?: return endedWith()
                handle(d) { each.emit(it) }
            }
        } finally {
            handoff.unclaim()
            drainIfIdle()
        }
    }

    override suspend fun <R> receive(block: suspend (MqttMessage) -> R): Received<R, C> {
        if (!handoff.claim()) throw AlreadyReceiving(filter)
        try {
            while (true) {
                val d = handoff.take() ?: return Received.Ended(endedWith())
                var result: Any? = NOTHING
                handle(d) { result = block(it) }
                if (result !== NOTHING) {
                    @Suppress("UNCHECKED_CAST")
                    return Received.Value(result as R)
                }
            }
        } finally {
            handoff.unclaim()
            drainIfIdle()
        }
    }

    override suspend fun unsubscribe(): CallResult<Unit, SubscribeFailure> = core.unsubscribe(this)

    /** The end the hand-off took: this stream's, in its codes. */
    @Suppress("UNCHECKED_CAST")
    private fun endedWith(): End<C> = handoff.endedWith() as End<C>

    /** Runs the handler on [d], then lets go of it: acknowledged in order, or with a failure if the handler failed. */
    private suspend inline fun handle(
        d: Delivery,
        crossinline each: suspend (MqttMessage) -> Unit,
    ) {
        val primary = d.primary
        if (!primary.ordered) atMostOnceQueued.addAndFetch(-1)
        if (primary.ordered && primary.epoch != core.epochNow()) {
            // The link it came on is gone and its place with it: the server redelivers it, so it is not handled here.
            core.finish(d, failed = false)
            return
        }
        message.bind(d.bytes, primary.layout)
        var failed = false
        try {
            when (val bound = request.handlerBound) {
                HandlerBound.None -> each(message)
                is HandlerBound.Within ->
                    try {
                        withTimeout(bound.time) { each(message) }
                    } catch (timeout: TimeoutCancellationException) {
                        failed = true
                        core.failed(HandlerFailure.TimedOut(message.topic(), bound.time))
                    }
            }
        } catch (cancelled: CancellationException) {
            message.unbind()
            core.finish(d, failed = true)
            throw cancelled
        } catch (thrown: Throwable) {
            failed = true
            core.failed(HandlerFailure.Threw(message.topic(), HandlerFailed(thrown)))
        }
        message.unbind()
        core.finish(d, failed)
    }

    /**
     * With no receiver running and the stream ended, lets go of what is queued, unhandled. Looks again after letting go
     * of the claim: an item that landed while another drainer held it is that drainer's to see, or this one's.
     */
    private fun drainIfIdle() {
        while (handoff.endedWith() != null && !handoff.isEmpty() && handoff.claim()) {
            try {
                while (true) {
                    val d = handoff.poll() ?: break
                    if (!d.primary.ordered) atMostOnceQueued.addAndFetch(-1)
                    core.finish(d, failed = false)
                }
            } finally {
                handoff.unclaim()
            }
        }
    }

    override fun toString(): String = "MqttSubscription($request, ${flow.value})"

    internal companion object {
        const val PENDING = 0
        const val ACTIVE = 1
        private val NOTHING = Any()

        /** A shared subscription (`$share/group/filter`) matches by its filter. */
        fun matchingFilter(filter: String): String {
            if (!filter.startsWith("\$share/")) return filter
            val slash = filter.indexOf('/', 7)
            return if (slash < 0) filter else filter.substring(slash + 1)
        }
    }
}

/** MQTT topic matching (§4.7) over UTF-8 bytes, allocation-free. */
internal object TopicMatch {
    private const val SLASH = '/'.code.toByte()
    private const val PLUS = '+'.code.toByte()
    private const val HASH = '#'.code.toByte()
    private const val DOLLAR = '$'.code.toByte()

    /** Whether filter [f] (its first [fLength] bytes from 0) matches the topic at [tAt], [tLength] bytes of [t]. */
    fun matches(
        f: ReadBuffer,
        fLength: Int,
        t: ReadBuffer,
        tAt: Int,
        tLength: Int,
    ): Boolean {
        val f0 = f.position()
        // A wildcard first level does not match a topic starting with '$' (§4.7.2).
        if (tLength > 0 && t[tAt] == DOLLAR && fLength > 0 && (f[f0] == PLUS || f[f0] == HASH)) return false
        var fi = 0
        var ti = 0
        while (true) {
            if (fi < fLength && f[f0 + fi] == HASH) return true
            if (fi < fLength && f[f0 + fi] == PLUS) {
                fi++
                while (ti < tLength && t[tAt + ti] != SLASH) ti++
            } else {
                while (fi < fLength && f[f0 + fi] != SLASH) {
                    if (ti >= tLength || t[tAt + ti] != f[f0 + fi]) return false
                    fi++
                    ti++
                }
                if (ti < tLength && t[tAt + ti] != SLASH) return false
            }
            val filterDone = fi >= fLength
            val topicDone = ti >= tLength
            if (filterDone && topicDone) return true
            // "a/#" matches "a" too: the topic ended where the filter has only "/#" left.
            if (topicDone) return fi + 2 == fLength && f[f0 + fi + 1] == HASH
            if (filterDone) return false
            fi++
            ti++
        }
    }
}
