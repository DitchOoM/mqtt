package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadView
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.HandOut
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.InboundView
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * One inbound PUBLISH, lent to a handler: valid only until the handler returns. Nothing is copied: [payload] and
 * [topic] are views of the received bytes. One instance per subscription, reused for every message.
 */
@OptIn(MqttCodecInternals::class)
public class MqttMessage internal constructor() {
    private var packet: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    // Over from the start: a message that is not bound has no topic to read.
    private var lent: LentTopicName = LentTopicName.Over
    private var topicLength = 0
    private var payloadAt = 0
    private var end = 0
    private var flags = 0

    /** The packet's own buffer, its whole extent readable: what the 5.0 view of the properties reads by absolute index. */
    internal val received: ReadBuffer
        get() {
            packet.setLimit(end)
            return packet
        }

    /** Where the property block starts (its length first) and ends: the same place on 3.1.1, which has none. */
    internal var propertiesAt = 0
        private set
    internal val propertiesEnd: Int get() = payloadAt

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

    /**
     * The topic name, lent: a view of the received bytes, valid until the handler returns; every use after that, a copy
     * kept in a field included, throws [com.ditchoom.mqtt.LentTopicAfterScope]. Nothing is allocated;
     * [LentTopicName.owned] copies it.
     */
    public val topic: LentTopicName get() = lent

    internal fun bind(
        bytes: ReadBuffer,
        layout: InboundView,
        topic: InboundTopic,
    ) {
        val start = bytes.position()
        packet = bytes
        when (topic) {
            InboundTopic.InFrame -> {
                lent = LentTopicName.open(bytes, start + layout.topicOffset, layout.topicLength)
                topicLength = layout.topicLength
            }
            is InboundTopic.Resolved -> {
                lent = LentTopicName.over(topic.name)
                topicLength = topic.name.utf8Length
            }
        }
        propertiesAt = start + layout.topicOffset + layout.topicLength + (if (layout.flags and QOS_BITS != 0) 2 else 0)
        payloadAt = start + layout.payloadOffset
        end = bytes.limit()
        flags = layout.flags
    }

    internal fun unbind() {
        packet = ReadBuffer.EMPTY_BUFFER
        // Nothing is left to read: no properties, and an empty payload.
        propertiesAt = 0
        payloadAt = 0
        end = 0
        LentTopicName.close(lent)
    }

    override fun toString(): String = "MqttMessage($qos, $retain, topic=$topicLength B, payload=${end - payloadAt} B)"

    private companion object {
        const val QOS_BITS = 0b0110
    }
}

/**
 * A live subscription: the messages its filter matches, in arrival order, until it ends. QoS 1/2 messages are
 * acknowledged after their handler returns, in arrival order: a handler may finish out of order, a stuck one holds the
 * acknowledgements of later messages only (no default timeout; see [MqttSubscribe.handlerBound]). A handler that throws
 * gets its message acknowledged with a failure (5.0: 0x80; 3.1.1: a plain acknowledgement), reported on
 * [Mqtt.handlerFailures], not redelivered. A link lost while a handler runs means the server redelivers.
 *
 * One receiver at a time. There is no `Flow` here; to have one: `flow { subscription.readEach { emit(it.payload…) } }`.
 */
public interface MqttSubscription {
    /**
     * Runs [each] for every message until the subscription ends, and answers how it ended. A message is valid only inside [each]; a slow
     * [each] is the backpressure. Nothing is thrown for the link's sake: every way the subscription can end is the [End] it returns.
     */
    public suspend fun readEach(each: FlowCollector<MqttMessage>): End

    /** Runs [block] on the next message and answers its result, or the [End] the subscription ended with. */
    public suspend fun <R> read(block: suspend (MqttMessage) -> R): Outcome<R, Failure>

    /** Open, then ended for good. */
    public val state: StateFlow<StreamState>

    /** The filter as subscribed. */
    public val filter: TopicFilter

    /**
     * The QoS the server granted this filter (its SUBACK): at most what was asked for, lower when the server takes the filter at
     * a lower QoS (3.1.1 §3.9.3; 5.0 §3.9.3). Never silent: the same value for every reader of one filter, and it changes when a
     * fresh session asks again and the server answers differently. After the filter is gone, what it last was.
     */
    public val granted: QoS

    /** QoS 0 messages dropped because [MqttSubscribe.atMostOnceQueue] was full. */
    public val dropped: Long

    /** Messages that did not decode and that no `unreadable` handler of [readEach] took: counted here, never silently dropped. */
    public val unreadable: Long

    /** Sends UNSUBSCRIBE and ends this stream ([End.WeFinished]); messages still queued are acknowledged unhandled. */
    public suspend fun unsubscribe(): CallResult<Unit>
}

/** A second [readEach] or [read] on a subscription while one runs. */
public class AlreadyReceiving(
    public val filter: TopicFilter,
) : IllegalStateException() {
    override val message: String get() = "one receiver at a time on $filter"
}

/**
 * One inbound PUBLISH on its way to its handlers: the kept bytes, its place in the ordered ring, and how many handlers
 * still hold it. When several subscriptions match, the first gets this record and the others a share with a slice of
 * their own, which they read through a [ReadView] of their own. Pooled.
 */
internal class Delivery : Pooled {
    override var nextFree: Pooled? = null
    override val inPool = AtomicInt(0)

    /** The kept packet; on the primary only. */
    val kept = HeldPacket()
    var seq: Seq = Seq(0)
    var ordered: Boolean = false
    var layout: InboundView = InboundView(0)
    var topic: InboundTopic = InboundTopic.InFrame
    var epoch: Int = 0

    /** The received packet, shared by every entry of one PUBLISH (its cursor never moves); set on the primary only. */
    var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** Where the packet starts in [bytes], and its length: each reader's [ReadView] is pointed at that range. */
    var from: Int = 0
    var length: Int = 0
    var primary: Delivery = this
    val pending = AtomicInt(0)
    val abandoned = AtomicInt(0)

    /** Whether its handlers get it; on the primary only. */
    val handOut = HandOut()
}

/**
 * One subscription's registration: its filter's bytes for matching on the lane, and the hand-off to its handler. The
 * [matcher] is the filter encoded once, in the connection's memory, when the subscription was made; it is given back by
 * [release], on the lane, once nothing is routed to this subscription any more.
 */
internal class Route(
    private val core: ClientCore<*, *>,
    internal val request: MqttSubscribe,
    capacity: Int,
    private val matcher: EncodedTopic,
    /** How long its messages mean something. */
    val lasts: ClientCore.Lasts = ClientCore.Lasts.WithTheSession,
) : MqttSubscription {
    internal val handoff = Handoff<Delivery>(capacity)
    private val message = MqttMessage()

    // This reader's view of each message, allocated once with the reader and re-pointed per message: no slice, no allocation.
    // One receiver at a time (the hand-off's claim), so the view is never lent twice: a second receiver, inside a handler
    // or not, throws AlreadyReceiving before it can reach [handle].
    private val view = ReadView()
    private val atMostOnceQueued = AtomicInt(0)
    private val left = AtomicInt(0)
    private val droppedCount = AtomicLong(0)
    private val flow = MutableStateFlow<StreamState>(StreamState.Open)

    /** The exact filter string the broker holds this subscription under: the key of its [Held]. */
    internal val key: String = request.filter.toString()

    override val filter: TopicFilter get() = request.filter
    override val dropped: Long get() = droppedCount.load()
    private val unreadableCount = AtomicLong(0)
    override val unreadable: Long get() = unreadableCount.load()

    fun countUnreadable() {
        unreadableCount.addAndFetch(1)
    }

    override val granted: QoS
        get() {
            val now = core.grantedOf(key, lastGranted)
            lastGranted = now
            return now
        }

    @Volatile private var lastGranted: QoS = request.qos
    override val state: StateFlow<StreamState> = flow.asStateFlow()

    /** Lane: whether this route's filter matches the topic at [at], [length] bytes of [bytes]. */
    fun matches(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = matcher.matchesValidated(bytes, at, length)

    /** Lane: whether this route's filter matches the topic [name], one a Topic Alias resolved to. */
    fun matches(name: EncodedTopic): Boolean = matcher.matches(name)

    /** The reader is gone: true for the first caller to say so, so what a leaving reader gives back is given back once. Any thread. */
    fun leaves(): Boolean = left.compareAndSet(0, 1)

    /** Lane (or after the lane has ended): gives the filter's bytes back. Nothing may match against this route after it. */
    fun release() = matcher.close()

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
    fun end(end: End) {
        if (!handoff.end(end)) return
        flow.value = StreamState.Ended(end)
        drainIfIdle()
    }

    /** Whether a message that waited may go to this reader. */
    private enum class Reads { NotYet, Begun }

    @Volatile private var reads = Reads.NotYet

    /** Whether the application receives, or did: a subscription that ends before that has not seen what waited for it. */
    val isRead: Boolean get() = reads == Reads.Begun

    /** Lane: something that waits is for this reader too, so what comes after it waits as well. */
    var turn = Turn.Next

    enum class Turn { Next, Behind }

    private fun beginsToRead() {
        if (reads == Reads.Begun) return
        reads = Reads.Begun
        core.readerCame()
    }

    override suspend fun readEach(each: FlowCollector<MqttMessage>): End {
        if (!handoff.claim()) throw AlreadyReceiving(filter)
        beginsToRead()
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

    override suspend fun <R> read(block: suspend (MqttMessage) -> R): Outcome<R, Failure> {
        if (!handoff.claim()) throw AlreadyReceiving(filter)
        beginsToRead()
        try {
            while (true) {
                val d = handoff.take() ?: return Outcome.failed(endedWith())
                var result: Any? = NOTHING
                handle(d) { result = block(it) }
                if (result !== NOTHING) {
                    @Suppress("UNCHECKED_CAST")
                    return Outcome.ok(result as R)
                }
            }
        } finally {
            handoff.unclaim()
            drainIfIdle()
        }
    }

    override suspend fun unsubscribe(): CallResult<Unit> = core.unsubscribe(this)

    /**
     * Leaves without waiting for the broker: nothing more is routed here, and the filter's UNSUBSCRIBE goes out when nobody else reads it
     * (never when it was not sent, e.g. a subscribe made and left while offline). Not suspending, so a cancelled caller can do it.
     */
    fun leave() {
        core.callerLeft(this)
        core.takeBackIfOrphaned(key, Place.Wanted)
    }

    /** The end the hand-off took: this stream's. */
    private fun endedWith(): End = handoff.endedWith()!!

    /** Runs the handler on [d], then lets go of it: acknowledged in order, or with a failure if the handler failed. */
    private suspend inline fun handle(
        d: Delivery,
        crossinline each: suspend (MqttMessage) -> Unit,
    ) {
        val primary = d.primary
        if (!primary.ordered) atMostOnceQueued.addAndFetch(-1)
        if (primary.ordered && primary.epoch != core.epochNow() && core.machines.places.comesAgain(primary.seq, primary.layout)) {
            // The link it came on is gone and its place with it: the server's second copy is handled, not this one.
            core.finish(d, failed = false)
            return
        }
        if (!primary.handOut.begins(core.machines.handlers)) {
            core.finish(d, failed = false)
            return
        }
        // The view's block answers whether the handler failed: nothing the block sets is captured from outside it.
        val failed =
            try {
                view.over(primary.bytes, primary.from, primary.length) { lent ->
                    message.bind(lent, primary.layout, primary.topic)
                    var failedHere = false
                    try {
                        when (val bound = request.handlerBound) {
                            HandlerBound.None -> each(message)
                            is HandlerBound.Within ->
                                try {
                                    withTimeout(bound.time) { each(message) }
                                } catch (timeout: TimeoutCancellationException) {
                                    failedHere = true
                                    core.failed(HandlerFailure.TimedOut(message.topic.owned(), bound.time))
                                }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (thrown: Throwable) {
                        failedHere = true
                        core.failed(HandlerFailure.Threw(message.topic.owned(), End.Threw(thrown)))
                    } finally {
                        message.unbind()
                    }
                    failedHere
                }
            } catch (cancelled: CancellationException) {
                // The view's block is over before the bytes are let go of.
                core.finish(d, failed = true)
                throw cancelled
            }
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
                    core.drop(d)
                }
            } finally {
                handoff.unclaim()
            }
        }
    }

    override fun toString(): String = "MqttSubscription($request, ${flow.value})"

    internal companion object {
        private val NOTHING = Any()
    }
}
