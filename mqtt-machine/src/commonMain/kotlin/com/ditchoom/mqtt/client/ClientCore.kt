@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.AfterViolation
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.DisconnectOp
import com.ditchoom.mqtt.connection.Files
import com.ditchoom.mqtt.connection.Forgetting
import com.ditchoom.mqtt.connection.From
import com.ditchoom.mqtt.connection.HeadedBody
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.LinkLimits
import com.ditchoom.mqtt.connection.ListBody
import com.ditchoom.mqtt.connection.ListOp
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.OverLimit
import com.ditchoom.mqtt.connection.PacketCopy
import com.ditchoom.mqtt.connection.PublishBody
import com.ditchoom.mqtt.connection.PublishOp
import com.ditchoom.mqtt.connection.Reception
import com.ditchoom.mqtt.connection.Recording
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.RestoredPublish
import com.ditchoom.mqtt.connection.SessionAtBroker
import com.ditchoom.mqtt.connection.SessionAtServer
import com.ditchoom.mqtt.connection.StaleSession
import com.ditchoom.mqtt.connection.Standing
import com.ditchoom.mqtt.connection.StoredOverLimit
import com.ditchoom.mqtt.connection.StoredSubscription
import com.ditchoom.mqtt.connection.SubscriptionIds
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.mqtt.connection.Wire
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Session
import com.ditchoom.sansio.call.SessionStates
import com.ditchoom.sansio.call.rules
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.time.Duration

/** [com.ditchoom.sansio.Limits.maxInFlightOps] below what a client needs: one caller place plus its own two. */
public class InFlightTooFew(
    public val asked: Int,
) : IllegalArgumentException() {
    override val message: String get() = "a client needs at least ${ClientCore.CONTROL_PLACES + 1} operations in flight, not $asked"
}

/**
 * One MQTT client: the sans-io [Session] over the version's machines, plus what a session does not do: publishes that
 * wait for a milestone, subscriptions that route inbound messages to handlers, and the hand-back of each handled message
 * to the ordered ring. Version specifics are the four abstract members.
 */
internal abstract class ClientCore<C, X>(
    internal val transport: Transport,
    internal val wire: Wire<C>,
    internal val settings: MqttSettings,
    /** What starts the job that hands facts to the observer: off the caller's thread by default; a test rig drains where it can see it. */
    internal val drains: DrainStart = ObserverDrains,
    /** What it keeps beyond the process. */
    records: Records = Records.None,
) : com.ditchoom.mqtt.connection.Inbound {
    init {
        if (settings.limits.maxInFlightOps <= CONTROL_PLACES) throw InFlightTooFew(settings.limits.maxInFlightOps)
    }

    internal val where = if (records is Records.In) records.at else SessionNumbers.next()
    internal val states = SessionStates()

    /** What the broker holds of the session, once a link is accepted; [MqttConnection.NotConnected] otherwise. Written on the lane. */
    abstract val connection: StateFlow<MqttConnection>

    internal val machines =
        MqttMachines(
            wire,
            settings.limits,
            this,
            settings.connAckWithin,
            settings.closeWithin,
            settings.peer.rules(where),
            transport.memory,
            records,
        )
    internal val session: Session =
        Session(machines, settings.limits, settings.reconnect, states, settings.peer.observer).also { machines.serve(it) }

    /** Callers' places; the last [CONTROL_PLACES] are the lane's own (SUBSCRIBE again, DISCONNECT). */
    private val places = Semaphore(settings.limits.maxInFlightOps - CONTROL_PLACES)

    init {
        val now = transport.clock.now()
        for (op in machines.restored) op.placedBefore(now)
        // What an earlier process left has places already.
        val left = machines.stored.outbound.size + machines.stored.sent.size
        repeat(left) { if (!places.tryAcquire()) throw StoredOverLimit(left, settings.limits.maxInFlightOps - CONTROL_PLACES) }
    }

    override fun restoredIsOver() = owed.release()

    override fun restoredIsGivenUp() {
        givenUp++
    }

    internal val answers = PublishAnswers(wire.reasons)
    private val made = Made<ClientPublish>()
    private val publishes = Pool { ClientPublish(this).also { made.add(it) } }

    /** Every publish operation this client made; the pool gives each one use after another. */
    internal fun everMade(): List<ClientPublish> = ArrayList<ClientPublish>().also { all -> made.each { all += it } }

    // The QoS 1/2 publishes not finished: how many, and their bytes. Any thread.
    private val outgoingCounted = AtomicInt(0)
    private val outgoingHeld = AtomicLong(0)

    internal fun outgoingCount(): Int = outgoingCounted.load() + machines.restored.count { it.isListed }

    internal fun outgoingBytes(): Long = outgoingHeld.load() + machines.restored.sumOf { if (it.isListed) it.body.size.toLong() else 0L }

    /**
     * The QoS 1/2 publishes not finished now, each as it was when read: a use that finished or was reused while it was read is left
     * out. Any thread; the lane takes no lock for it and publishing allocates nothing for it.
     */
    internal fun outgoing(): List<OutgoingPublish> {
        val out = ArrayList<OutgoingPublish>()
        for (op in machines.restored) {
            if (!op.isListed) continue
            val since = Nanos(op.placedAt)
            out += OutgoingPublish(op.topic, op.qos, op.body.payloadBytes, since, Origin.BeforeRestart, op.key, op, op.generation())
        }
        made.each { op ->
            val generation = op.visibleGeneration
            if (!op.isUnfinished(generation)) return@each
            val qos = op.qos
            if (qos == QoS.AtMostOnce) return@each
            val topic = op.topic
            val size = op.body.payloadBytes
            val since = op.placedAt
            val key = op.key
            // Still that use, whatever became of it meanwhile (its first write included): what was read is its own.
            if (!op.isUnfinished(generation)) return@each
            out += OutgoingPublish(topic, qos, size, Nanos(since), Origin.ThisRun, key, op, generation)
        }
        return out
    }

    /** [op] is a QoS 1/2 publish that is about to be queued: it is counted until it ends. */
    private fun counted(op: ClientPublish) {
        if (op.qos == QoS.AtMostOnce) return
        op.countedBytes = op.heldBytes
        outgoingCounted.incrementAndFetch()
        outgoingHeld.addAndFetch(op.countedBytes)
        op.countedUse.store(op.generation())
    }

    /**
     * Use [generation] of [op], counted with [bytes], ended (whichever of its ends comes first): not counted any more. A use that
     * is over already changes nothing, also when the operation has its next use by now.
     */
    internal fun uncounted(
        op: ClientPublish,
        generation: Long,
        bytes: Long,
    ) {
        if (!op.countedUse.compareAndSet(generation, ClientPublish.NOT_COUNTED)) return
        outgoingCounted.decrementAndFetch()
        outgoingHeld.addAndFetch(-bytes)
    }

    // The bytes of every message in the queue, counted against Limits.maxQueuedSendBytes.
    private val heldBytes = AtomicLong(0)

    /** The bytes of every message in the queue now: what [com.ditchoom.sansio.Limits.maxQueuedSendBytes] bounds. */
    internal fun queuedBytes(): Long = heldBytes.load()

    internal val offlineNow: PublishAnswer.Over = PublishAnswer.NeverLeft(OfflineNow)
    internal val memory: BufferFactory get() = transport.memory
    private val deliveries = Pool { Delivery() }
    private val book = FilterBook().also { it.restore(machines.stored.subscriptions.map { s -> s.what }) }

    // UNSUBSCRIBEs for filters nobody reads, waiting for a caller's place to be free.
    private val owed = Owed<TakeBack>(places) { startTakeBack(it) }
    private val epoch = AtomicInt(0)

    /** The count of links that ended, as a flow: a caller waiting for a place leaves when it moves. */
    private val linkEnds = MutableStateFlow(0)
    private val queueCapacity = wire.inboundWindow
    private var matched = arrayOfNulls<Route>(4)

    // Made when the session runs (it needs the connection's memory for its filter): before the first link, so before any delivery.
    @Volatile private var catchAll: Route? = null

    // Routes nothing matches against any more, waiting for the lane to give their filter bytes back.
    private val retired = AtomicReference<List<Route>>(emptyList())

    // The lane is over: a route retired now has nobody matching against it.
    @Volatile private var laneEnded = false
    internal val unmatchedCount = AtomicLong(0)
    internal val failures = MutableSharedFlow<HandlerFailure>(0, FAILURE_BUFFER, BufferOverflow.DROP_OLDEST)

    // ── version specifics ───────────────────────────────────────────────────────────────────────────────────────────

    /** What a publish with nothing extra carries: nothing on 3.1.1 (it has no publish extras), 5.0's empty [PublishProperties]. */
    abstract val plain: X

    abstract fun newBody(): PublishBody

    /** The size of the PUBLISH to [topic] at [qos] with no payload; throws for a topic that cannot be sent. */
    abstract fun emptySize(
        topic: TopicName,
        qos: QoS,
        extras: X,
    ): Int

    /**
     * The room to keep before a message in its own memory, so that a store gets the whole packet there ([OwnedBytes.packet]): none
     * without a store. A topic that cannot be sent needs none: [reset] refuses it next.
     */
    private fun before(
        topic: TopicName,
        qos: QoS,
        extras: X,
    ): Int {
        if (!machines.keepsMessages || qos == QoS.AtMostOnce) return 0
        return try {
            emptySize(topic, qos, extras) + OwnedBytes.LENGTH_GROWTH
        } catch (_: IllegalArgumentException) {
            0
        }
    }

    /** Resets [body] (one [newBody] made) to this publish; throws, changing nothing, for a topic that cannot be sent. */
    abstract fun reset(
        body: PublishBody,
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        extras: X,
    )

    /** The SUBSCRIBE that asks for [held]: its filter at its QoS and options, and (5.0) its Subscription Identifier. */
    abstract fun subscribeBody(held: Held): ListBody

    abstract fun unsubscribeBody(filter: TopicFilter): ListBody

    /** What a version runs beside its session, in [scope]; cancelled when the session is over. Nothing on 3.1.1. */
    internal open fun beside(scope: CoroutineScope): Job? = null

    /** The session is over with [last]; every operation it held was told so before. */
    internal open fun over(last: End) = Unit

    /** Lane: the broker started a fresh session: it kept nothing of the one before. */
    internal open fun freshSession() = Unit

    /** Whether [key]'s filter is asked for on a fresh session before anything that waits in the queue. */
    internal open fun turnOf(key: String): Turn = Turn.InOrder

    // ── running ─────────────────────────────────────────────────────────────────────────────────────────────────────

    suspend fun run(): SessionClosed =
        coroutineScope {
            val unmatched = settings.unmatched
            val catchAll =
                when (unmatched) {
                    Unmatched.AckAndCount -> null
                    is Unmatched.To ->
                        context(
                            transport.memory,
                        ) { open(MqttSubscribe(TopicFilter.of("#"), QoS.ExactlyOnce), Lasts.WithTheSession) }
                }
            this@ClientCore.catchAll = catchAll
            val helper =
                if (catchAll != null && unmatched is Unmatched.To) {
                    launch { catchAll.readEach { unmatched.handler.unmatched(it) } }
                } else {
                    null
                }
            var last: End = End.WeFinished
            val extra = beside(this)
            try {
                val closed = session.runOn(dialled(this))
                last = closed.last.asEnd()
                tell(sessionAfter(closed.last))
                closed
            } catch (e: Throwable) {
                // Our own code threw on the lane: the routes end as the session's waiters did, never as a clean end.
                if (e !is CancellationException) last = End.Threw(e)
                tell(sessionLeft(if (e is CancellationException) WhyRemains.Cut else WhyRemains.Failed(last)))
                throw e
            } finally {
                machines.sessionOver(last)
                val over = book.takeAll()
                for (r in over.routes) {
                    r.end(last)
                    r.release()
                }
                // Nobody will answer what waits on the broker now: its waiters end with the session.
                for (h in over.held) {
                    when (val stage = h.stage) {
                        is Stage.Asking -> stage.ask.complete(AskResult.Failed(last))
                        is Stage.Leaving -> stage.done.complete(Unit)
                        Stage.Granted -> Unit
                    }
                }
                catchAll?.end(last)
                catchAll?.release()
                laneEnded = true
                publishes.drain { it.owned.free() }
                // No place will be free for these: the session they would have gone on has ended.
                for (op in owed.takeAll()) book.left(op.key, op.leaving)
                sweep()
                over(last)
                helper?.cancel()
                extra?.cancel()
            }
        }

    /** The transport as the session dials it: what one dial of the session is, beyond one link of [transport]. */
    private fun dialled(links: CoroutineScope): Transport =
        when {
            wire.afterViolation == AfterViolation.SayWhy -> LeavingTransport(transport, machines, links)
            wire.staleSession == StaleSession.Wiped -> OneConnect(transport, machines, ::isOpen)
            else -> transport
        }

    /** The QoS the server granted the filter [key] now: [asked] while it is not held (the reader left, or the session ended). */
    internal fun grantedOf(
        key: String,
        asked: QoS,
    ): QoS {
        val held = book.snapshot().find(key)
        return if (held === Held.Absent) asked else held.granted
    }

    /** Operations a caller (or a reader leaving) holds a place for and the session has not answered: what an end would leave. */
    fun unsettled(): Int = (settings.limits.maxInFlightOps - CONTROL_PLACES - places.availablePermits).coerceAtLeast(0)

    /** Whether close was asked: when (the transport's clock) and within what limit, as the first one asked. */
    private sealed interface CloseAsk {
        object NotYet : CloseAsk

        class Asked(
            at: Nanos,
            val within: Duration,
        ) : CloseAsk {
            val until: Nanos = Nanos(at.raw + within.inWholeNanoseconds.coerceIn(0, Long.MAX_VALUE - at.raw))
        }
    }

    private val closeAsk = AtomicReference<CloseAsk>(CloseAsk.NotYet)

    /** Whether close was not asked yet. */
    private fun isOpen(): Boolean = closeAsk.load() === CloseAsk.NotYet

    /** What is known of the session at the broker once this client is over: [None] when the broker can hold none. */
    private sealed interface AtEnd {
        object None : AtEnd

        class Told(
            val outcome: ForgetOutcome,
        ) : AtEnd
    }

    /**
     * What the broker holds of the session now that this client ended with [last]. On 3.1.1 it is made to forget with a second
     * connection ([Forgetting.ByCleanConnect]): only when a link carried our DISCONNECT, and only within what is left of the
     * close's limit, so close never takes longer than asked, and a refusal or a timeout is no failure of the close.
     */
    private suspend fun sessionAfter(last: Failure): AtEnd {
        val ask = closeAsk.load()
        if (ask !is CloseAsk.Asked) return sessionLeft(WhyRemains.Failed(last))
        if (ask.within <= Duration.ZERO) return sessionLeft(WhyRemains.Cut)
        val late = transport.clock.now().raw >= ask.until.raw
        val orderly = last === End.WeFinished && machines.atServer.goodbye == SessionAtServer.Goodbye.Said
        val again = wire.forgetting == Forgetting.ByCleanConnect && machines.atServer.atBroker == SessionAtServer.AtBroker.MayHold
        return when {
            orderly && again && !late -> AtEnd.Told(forgetByCleanConnect(ask.until))
            orderly || late -> sessionLeft(WhyRemains.NotInTime)
            last === End.WeFinished -> sessionLeft(WhyRemains.NoLink)
            else -> sessionLeft(WhyRemains.Failed(last))
        }
    }

    /** What the broker holds of the session when nothing more is said to it: [why], unless the app asked for a kept one. */
    private fun sessionLeft(why: WhyRemains): AtEnd =
        when (machines.atServer.atBroker) {
            SessionAtServer.AtBroker.Nothing -> AtEnd.None
            SessionAtServer.AtBroker.ToldToForget -> AtEnd.Told(ForgetOutcome.Forgotten)
            SessionAtServer.AtBroker.MayHold ->
                AtEnd.Told(ForgetOutcome.MayRemain(if (machines.atServer.keptAsAsked()) WhyRemains.KeptAsAsked else why))
        }

    private fun tell(end: AtEnd) {
        when (end) {
            AtEnd.None -> Unit
            // The observer's contract: facts reach it on its own delivery job, never on this coroutine's thread.
            is AtEnd.Told -> Watch.of(settings.peer.observer, drains).tell { MqttSessionLeft(end.outcome, where) }
        }
    }

    /** Dials once more, clean, and says DISCONNECT, until [until] at the latest: what came of it. Only 3.1.1 has it. */
    internal open suspend fun forgetByCleanConnect(until: Nanos): ForgetOutcome = ForgetOutcome.MayRemain(WhyRemains.NoLink)

    /**
     * What the owner runs when a close is asked while no link exists (a dial is pending): the session finishes a dial it started, and
     * a dial may never answer, while there is nobody to say goodbye to. Set by the owner that runs the pump.
     */
    @Volatile internal var dialPendingClose: (() -> Unit)? = null

    fun close(within: Duration = settings.closeWithin) {
        closeAsk.compareAndSet(CloseAsk.NotYet, CloseAsk.Asked(transport.clock.now(), within))
        session.close(within, EndCode.None)
        // No link, so no goodbye and nothing to wait for: the dial in progress is abandoned. (A link not yet answered by CONNACK has a
        // machine: it keeps its limit.)
        if (!machines.hasLink() && states.state.value is SessionState.Connecting) dialPendingClose?.invoke()
        val op = ClientDisconnect(machines)
        session.reserve(op, {}, {}) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
    }

    // ── publish ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Not itself suspending: a publish that answers once [PublishState.Queued] with a caller's place free now runs to its
     * answer here, with no coroutine frame; anything else is a tail call to [publishSuspending].
     *
     * The queue owns the message from the moment it is placed ([OwnedBytes]): its caller may reuse or free [payload] when this
     * returns or suspends, or when it is cancelled. A QoS 0 publish while no link is Live fails at once ([OfflineNow]).
     */
    suspend fun publish(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Until,
        extras: X = plain,
        key: PublishKey = PublishKey.None,
    ): PublishAnswer {
        if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
        if (until !== Until.Placed || !places.tryAcquire()) {
            return publishSuspending(topic, payload, qos, retain, until, extras, key)
        }
        val op = publishes.take()
        val refused =
            try {
                prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)
            } catch (e: Throwable) {
                owed.release()
                throw e
            }
        if (refused != null) {
            owed.release()
            return refused
        }
        op.until = until
        return place(op) ?: PublishAnswer.Placed
    }

    private suspend fun publishSuspending(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Until,
        extras: X,
        key: PublishKey,
    ): PublishAnswer {
        val op = publishes.take()
        prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)?.let { return it }
        return awaitPlace(op, until)
    }

    /**
     * As [publish], for a caller that writes the payload itself: [write] gets the queue's own memory for the message (room for
     * [capacity] bytes), so the payload is written once, straight into it, with no second copy. The generated API uses this.
     */
    suspend fun publishWriting(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        until: Until,
        capacity: Int,
        extras: X = plain,
        write: (WriteBuffer) -> Unit,
    ): PublishAnswer {
        if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
        // As [publish]: not itself suspending when it answers once placed and a place is free now.
        if (until !== Until.Placed || !places.tryAcquire()) {
            return publishWritingSuspending(topic, qos, retain, until, capacity, extras, write)
        }
        val op = publishes.take()
        val refused =
            try {
                prepare(op, topic, written(op, capacity, before(topic, qos, extras), write), qos, retain, extras)
            } catch (e: Throwable) {
                owed.release()
                throw e
            }
        if (refused != null) {
            owed.release()
            return refused
        }
        op.until = until
        return place(op) ?: PublishAnswer.Placed
    }

    /**
     * As [publishWriting] where the payload is [value] encoded by [codec]: no closure is made to carry them to the writer. An overflow of
     * the room throws [EncodeOverflow] and a throwing codec [EncodingFailure]; nothing is queued then and the memory is given back.
     */
    suspend fun <T> publishEncoding(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        until: Until,
        capacity: Int,
        value: T,
        codec: Encoder<T>,
        extras: X = plain,
        key: PublishKey = PublishKey.None,
    ): PublishAnswer {
        if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
        if (until !== Until.Placed || !places.tryAcquire()) {
            return publishEncodingSuspending(topic, qos, retain, until, capacity, value, codec, extras, key)
        }
        val op = publishes.take()
        val refused =
            try {
                prepare(op, topic, writtenEncoded(op, capacity, before(topic, qos, extras), value, codec), qos, retain, extras, key)
            } catch (e: Throwable) {
                owed.release()
                throw e
            }
        if (refused != null) {
            owed.release()
            return refused
        }
        op.until = until
        return place(op) ?: PublishAnswer.Placed
    }

    private suspend fun <T> publishEncodingSuspending(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        until: Until,
        capacity: Int,
        value: T,
        codec: Encoder<T>,
        extras: X,
        key: PublishKey,
    ): PublishAnswer {
        val op = publishes.take()
        prepare(
            op,
            topic,
            writtenEncoded(op, capacity, before(topic, qos, extras), value, codec),
            qos,
            retain,
            extras,
            key,
        )?.let { return it }
        return awaitPlace(op, until)
    }

    private fun <T> writtenEncoded(
        op: ClientPublish,
        capacity: Int,
        before: Int,
        value: T,
        codec: Encoder<T>,
    ): ReadBuffer {
        try {
            encodeInto(codec, value, op.owned.writer(capacity, before))
            return op.owned.written()
        } catch (e: Throwable) {
            discard(op)
            throw e
        }
    }

    private suspend fun publishWritingSuspending(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        until: Until,
        capacity: Int,
        extras: X,
        write: (WriteBuffer) -> Unit,
    ): PublishAnswer {
        val op = publishes.take()
        prepare(op, topic, written(op, capacity, before(topic, qos, extras), write), qos, retain, extras)?.let { return it }
        return awaitPlace(op, until)
    }

    /** What the caller wrote into [op]'s own memory; [op] is given back if the caller's block throws. */
    private fun written(
        op: ClientPublish,
        capacity: Int,
        before: Int,
        write: (WriteBuffer) -> Unit,
    ): ReadBuffer {
        try {
            write(op.owned.writer(capacity, before))
            return op.owned.written()
        } catch (e: Throwable) {
            discard(op)
            throw e
        }
    }

    suspend fun publishTracked(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        extras: X = plain,
        key: PublishKey = PublishKey.None,
    ): PublishHandle {
        val op = publishes.take()
        prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)?.let { return refusedHandle(it) }
        // acquirePlace gives [op] back itself on every way out that is not a place.
        acquirePlace(op)?.let { return refusedHandle(it) }
        val tracker = MutableStateFlow<PublishState>(PublishState.Open.Queued)
        op.tracker = ShownState(tracker)
        op.until = Until.Placed
        val generation = op.generation()
        place(op)?.let { failed -> tracker.value = PublishState.Ended.Failed(failed.unacked()) }
        return PublishHandle(tracker, op, generation)
    }

    /** As [publishTracked] where the payload is [value] encoded by [codec] into the queue's own memory (see [publishEncoding]). */
    suspend fun <T> publishTrackedEncoding(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        capacity: Int,
        value: T,
        codec: Encoder<T>,
        extras: X = plain,
        key: PublishKey = PublishKey.None,
    ): PublishHandle {
        val op = publishes.take()
        prepare(op, topic, writtenEncoded(op, capacity, before(topic, qos, extras), value, codec), qos, retain, extras, key)?.let {
            return refusedHandle(it)
        }
        acquirePlace(op)?.let { return refusedHandle(it) }
        val tracker = MutableStateFlow<PublishState>(PublishState.Open.Queued)
        op.tracker = ShownState(tracker)
        op.until = Until.Placed
        val generation = op.generation()
        place(op)?.let { failed -> tracker.value = PublishState.Ended.Failed(failed.unacked()) }
        return PublishHandle(tracker, op, generation)
    }

    /**
     * An operation holding a copy of [payload], for a question placed later ([placeQuestion]) or given back ([dropDraft]). Its bytes count
     * against the queue's from now on, as a queued message's do.
     */
    internal fun draft(payload: ReadBuffer): Drafted {
        val op = publishes.take()
        admit(op, payload.remaining().toLong())?.let { return Drafted.No(it.why) }
        return Draft(op, op.owned.copyOf(payload, 0))
    }

    /** As [draft], the message being [value] encoded by [codec] into the queue's own memory ([capacity] bytes of room), as [publishEncoding] does. */
    internal fun <T> draftEncoding(
        capacity: Int,
        value: T,
        codec: Encoder<T>,
    ): Drafted {
        val op = publishes.take()
        val view = writtenEncoded(op, capacity, 0, value, codec)
        admit(op, view.remaining().toLong())?.let { return Drafted.No(it.why) }
        return Draft(op, view)
    }

    /** [draft] was not placed and will not be: its memory goes back. */
    internal fun dropDraft(draft: Draft) = discard(draft.op)

    /**
     * Places [draft]'s message, following it with [tracker]. [claim] runs once everything but the queue is settled, with the generation
     * [Retractable.takeBack] names this use by: false means that it was given up meanwhile, and nothing is placed. Answers why nothing
     * was placed; null when it was, or was given up. Owns [draft] from here on, however it ends.
     */
    internal suspend fun placeQuestion(
        draft: Draft,
        topic: TopicName,
        qos: QoS,
        extras: X,
        tracker: PublishTracker,
        claim: PlacementClaim,
    ): PublishAnswer.Over? {
        val op = draft.op
        releaseHeld(op)
        prepare(op, topic, draft.view, qos, Retain.NotRetained, extras)?.let { return it }
        acquirePlace(op)?.let { return it }
        return placeQuestion(op, tracker, claim)
    }

    /**
     * As [placeQuestion], for a question that need not wait: [NoPlaceNow] when no caller's place is free, and [draft] is then still the
     * caller's. No coroutine.
     */
    internal fun placeQuestionNow(
        draft: Draft,
        topic: TopicName,
        qos: QoS,
        extras: X,
        tracker: PublishTracker,
        claim: PlacementClaim,
    ): PlacedNow {
        if (!places.tryAcquire()) return PlacedNow.NoPlaceNow
        val op = draft.op
        releaseHeld(op)
        val refused =
            try {
                prepare(op, topic, draft.view, qos, Retain.NotRetained, extras)
            } catch (e: Throwable) {
                owed.release()
                throw e
            }
        if (refused != null) {
            owed.release()
            return PlacedNow.Not(refused)
        }
        val failed = placeQuestion(op, tracker, claim) ?: return PlacedNow.Placed
        return PlacedNow.Not(failed)
    }

    /** What [placeQuestionNow] did. */
    internal sealed interface PlacedNow {
        /** In the queue, or given up by its caller meanwhile. */
        object Placed : PlacedNow

        object NoPlaceNow : PlacedNow

        class Not(
            val why: PublishAnswer.Over,
        ) : PlacedNow
    }

    /** [op] holds a caller's place. */
    private fun placeQuestion(
        op: ClientPublish,
        tracker: PublishTracker,
        claim: PlacementClaim,
    ): PublishAnswer.Over? {
        op.tracker = tracker
        op.until = Until.Placed
        // Whoever waits for the response ends with this process.
        op.keeps = PublishOp.Keeps.Identifier
        if (!claim.placed(op, op.generation())) {
            op.tracker = null
            discard(op)
            owed.release()
            return null
        }
        return place(op)
    }

    /** What [draft] made. */
    internal sealed interface Drafted {
        class No(
            val why: Failure,
        ) : Drafted
    }

    /** The queue's own copy of a payload, not placed yet. */
    internal class Draft(
        val op: ClientPublish,
        val view: ReadBuffer,
    ) : Drafted

    private fun refusedHandle(why: PublishAnswer.Over): PublishHandle =
        PublishHandle(MutableStateFlow(PublishState.Ended.Failed(why.unacked())), NothingToTakeBack, 0)

    /**
     * Sizes [op]'s PUBLISH over [view] (the message's own bytes) and admits it to the queue: its bytes are counted against
     * [com.ditchoom.sansio.Limits.maxQueuedSendBytes]. Answers the refusal (nothing was queued; [op] is given back), else null.
     * Throws, with [op] given back, for a topic that cannot be sent.
     */
    private fun prepare(
        op: ClientPublish,
        topic: TopicName,
        view: ReadBuffer,
        qos: QoS,
        retain: Retain,
        extras: X,
        key: PublishKey = PublishKey.None,
    ): PublishAnswer.Over? {
        try {
            reset(op.body, topic, view, qos, retain, extras)
        } catch (e: Throwable) {
            discard(op)
            throw e
        }
        op.reuse(op.body, qos)
        op.topic = topic
        op.key = key
        return admit(op, op.body.size.toLong())
    }

    /** Counts [size] bytes for [op] against the queue's limit; answers the refusal, with [op] given back, when they do not fit. */
    private fun admit(
        op: ClientPublish,
        size: Long,
    ): PublishAnswer.NeverLeft? {
        val allowed = settings.limits.maxQueuedSendBytes.inWholeBytes
        while (true) {
            val held = heldBytes.load()
            if (held + size > allowed) {
                discard(op)
                return PublishAnswer.NeverLeft(PublishQueueFull(Limit.QueuedSendBytes, allowed, held, size))
            }
            if (heldBytes.compareAndSet(held, held + size)) {
                op.heldBytes = size
                return null
            }
        }
    }

    /**
     * A caller's place for [op]: null when taken. While no link is up a full session refuses at once ([PublishQueueFull] for the
     * messages); while one is, the call waits for a place (its caller is slowed down by the session's own pace).
     */
    private suspend fun acquirePlace(op: ClientPublish): PublishAnswer.Over? {
        if (places.tryAcquire()) return null
        // Read before the link is looked at: a link that ends after this is seen as an end, never missed.
        val linkAt = linkEnds.value
        if (!machines.online()) return queueFull(op)
        try {
            if (!acquireWhileLinkStays(linkAt)) return queueFull(op)
        } catch (e: Throwable) {
            discard(op)
            throw e
        }
        return null
    }

    /** [op] is refused for want of a place while no link is up: it is given back, and its caller told how full the queue is. */
    private fun queueFull(op: ClientPublish): PublishAnswer.Over {
        val allowed = (settings.limits.maxInFlightOps - CONTROL_PLACES).toLong()
        discard(op)
        return PublishAnswer.NeverLeft(PublishQueueFull(Limit.InFlightOps, allowed, unsettled().toLong(), 1))
    }

    /**
     * Waits for a caller's place. False when the link that was up ended first ([linkAt]: the count of ended links when the caller
     * looked): from then on a new caller is refused at once, so one already waiting is too, not held until the next link frees places.
     */
    private suspend fun acquireWhileLinkStays(linkAt: Int): Boolean {
        var held = false
        try {
            coroutineScope {
                val watcher =
                    launch {
                        linkEnds.first { it != linkAt }
                        throw LinkDropped()
                    }
                places.acquire()
                held = true
                watcher.cancel()
            }
            return true
        } catch (_: LinkDropped) {
            if (held) places.release()
            return false
        } catch (e: CancellationException) {
            if (held) places.release()
            throw e
        }
    }

    private class LinkDropped : RuntimeException()

    private suspend fun awaitPlace(
        op: ClientPublish,
        until: Until,
    ): PublishAnswer {
        acquirePlace(op)?.let { return it }
        if (until === Until.Placed) {
            op.until = until
            return place(op) ?: PublishAnswer.Placed
        }
        return suspendCancellableCoroutine { waiter ->
            op.waiter = waiter
            op.until = until
            val ended = place(op)
            if (ended != null) waiter.resume(ended)
        }
    }

    /**
     * As [publish], followed by [tracker] to its end also when its caller leaves, and [claim] is told just before it is placed. Whatever ends
     * it unsent once it was placed is told to [tracker]; what refuses it before that is only answered, or thrown.
     */
    internal suspend fun publishFollowed(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        until: Until,
        extras: X,
        tracker: PublishTracker,
        claim: PlacementClaim,
    ): PublishAnswer {
        val answer = followed(topic, payload, qos, until, extras, tracker, claim)
        if (answer is PublishAnswer.Over) tracker.moved(PublishState.Ended.Failed(answer.unacked()))
        return answer
    }

    private suspend fun followed(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        until: Until,
        extras: X,
        tracker: PublishTracker,
        claim: PlacementClaim,
    ): PublishAnswer {
        if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
        val op = publishes.take()
        prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, Retain.NotRetained, extras)?.let { return it }
        acquirePlace(op)?.let { return it }
        return suspendCancellableCoroutine { waiter ->
            op.waiter = waiter
            op.until = until
            op.tracker = tracker
            val _ = claim.placed(op, op.generation())
            val ended = place(op)
            if (ended != null) {
                // Told here too: a caller that left in this moment does not hear the answer.
                tracker.moved(PublishState.Ended.Failed(ended.unacked()))
                waiter.resume(ended)
            }
        }
    }

    /** [op] never got a place: its bytes are not counted any more and it goes back to the pool. */
    private fun discard(op: ClientPublish) {
        releaseHeld(op)
        trimOrFree(op)
        publishes.give(op)
    }

    /** [op]'s message is over: its bytes are kept for the next one, unless the client has ended and nobody will free them later. */
    private fun trimOrFree(op: ClientPublish) {
        if (laneEnded) op.owned.free() else op.owned.trim()
    }

    /** Gives back the bytes [op] was counted for, once. */
    internal fun releaseHeld(op: ClientPublish) {
        val bytes = op.heldBytes
        if (bytes == 0L) return
        op.heldBytes = 0
        giveBytes(bytes)
    }

    /** [bytes] leave the queue's count. */
    internal fun giveBytes(bytes: Long) {
        heldBytes.addAndFetch(-bytes)
    }

    /**
     * Use [generation] of [op] was taken back: the lane lets go of it now, not when it would have written it. While no link took it in, the
     * session gives it up ([Session.cancelQueued]) and tells it on the lane ([ClientPublish.cancelled]); else the lane finds it in its queue.
     */
    internal fun letGo(
        op: ClientPublish,
        generation: Long,
    ) {
        // Not in the session's queue yet: whoever places it sees the take-back and comes here ([place]). Asked earlier, the session would
        // free its slot without telling the lane, and nobody would give the caller's place back.
        if (!op.wasSubmitted(generation)) return
        val at = op.seq
        // Still that use after its place was read: the place is not the next use's.
        if (op.generation() != generation || session.cancelQueued(at) == QueuedCancel.Cancelled) return
        machines.sends.lookAgain()
        session.laneWake.wake()
    }

    // SUBSCRIBEs whose caller left before they were written, as far as it knew: the lane looks at each at the end of its next pass.
    private val leavers = AtomicReference<List<AwaitedSubscribe>>(emptyList())

    /** [op]'s caller left. Any thread. */
    internal fun subscriberLeft(op: AwaitedSubscribe) {
        while (true) {
            val now = leavers.load()
            if (leavers.compareAndSet(now, now + op)) break
        }
        machines.sends.lookAgain()
        session.laneWake.wake()
    }

    /**
     * Lane: a SUBSCRIBE no link has run, whose caller left and whose filter nobody else reads, is given up now, as a message taken back is.
     * One that a link took in is the machines' to look after; one that was written keeps its place until the broker is asked again.
     */
    private fun giveUpUnread() {
        if (leavers.load().isEmpty()) return
        for (op in leavers.exchange(emptyList())) {
            if (op.isRan || op.standing(SessionAtBroker.Kept) !== Standing.Unwanted) continue
            val _ = session.cancelQueued(op.seq)
        }
    }

    /** Lane: the session gave up a SUBSCRIBE ([giveUpUnread]): its place goes back with this pass's. */
    internal fun placeGivenUp() {
        givenUp++
    }

    // The places of messages the session gave up in this pass. Lane only.
    private var givenUp = 0

    /** Lane: the session gave [op] up, and it is never used again ([com.ditchoom.sansio.CancelledOpReused]): it leaves the client for good. */
    internal fun retire(op: ClientPublish) {
        val _ = op.claimDone()
        op.owned.free()
        made.retire(op)
        givenUp++
    }

    // The session frees the slot of a message it gave up after telling it so, and a caller let in before that would find no slot free.
    override fun passEnded() {
        giveUpUnread()
        while (givenUp > 0) {
            givenUp--
            owed.release()
        }
    }

    /**
     * Reserves and submits [op]; answers the failure when the session has ended for good, or when the link that is up says
     * (CONNACK) it takes no such PUBLISH, else null. A link that is not up has said nothing yet: the call is queued and the
     * machine checks it against the limits of the link it is written on.
     */
    private fun place(op: ClientPublish): PublishAnswer.Over? {
        if (op.qos == QoS.AtMostOnce && !machines.online()) {
            op.waiter = null
            recycle(op)
            return offlineNow
        }
        op.placedAt = transport.clock.now().raw
        counted(op)
        op.visibleGeneration = op.generation()
        val limits = machines.limitsNow()
        val over = limits.overForPublish(op.qos, op.body)
        if (over != OverLimit.None) {
            op.waiter = null
            recycle(op)
            return PublishAnswer.NeverLeft(publishOverLimit(over, limits.valueOf(over), op, MqttOutcome.OVER_LIMIT))
        }
        return session.reserve(op, { overfull(op) }, { end ->
            op.waiter = null
            recycle(op)
            PublishAnswer.NeverLeft(end)
        }) { seq ->
            val generation = op.generation()
            op.placed(session, seq)
            session.submit(seq)
            op.isSubmitted(generation)
            // Taken back since it was offered to be: see [letGo].
            if (op.isTakenBack(generation)) letGo(op, generation)
            null
        }
    }

    /** How [op], settled as [o], ended without the server's yes; null when it did not. */
    internal fun overOf(
        op: PublishOp,
        o: MqttOutcome,
    ): PublishAnswer.Over? =
        when (o.kind) {
            MqttOutcome.WRITTEN, MqttOutcome.ACKED, MqttOutcome.COMPLETED -> null
            MqttOutcome.REFUSED -> PublishAnswer.BrokerSaidNo(wire.reasons.publishRefusal(o.reason))
            MqttOutcome.OVER_LIMIT -> PublishAnswer.NeverLeft(publishOverLimit(o.over, o.limit, op, o.kind))
            // Written on an earlier link, and now over what the new link allows: it may have arrived.
            MqttOutcome.RESEND_OVER_LIMIT -> PublishAnswer.MayHaveArrived(publishOverLimit(o.over, o.limit, op, o.kind))
            MqttOutcome.NOT_SENT_OFFLINE -> offlineNow
            MqttOutcome.NOT_SENT_EXPIRED -> PublishAnswer.NeverLeft(MessageExpired)
            MqttOutcome.NOT_SENT_TAKEN_BACK -> PublishAnswer.NeverLeft(PublishTakenBack)
            MqttOutcome.NOT_STORED -> PublishAnswer.NeverLeft(op.notStored())
            MqttOutcome.STILL_STORED -> PublishAnswer.InTheStore(machines.whyStillStored())
            else -> PublishAnswer.MayHaveArrived(SessionDiscarded)
        }

    override fun restoredEnded(
        op: RestoredPublish,
        outcome: MqttOutcome,
    ) {
        val over = overOf(op, outcome) ?: return
        Watch.of(settings.peer.observer, drains).tell { MqttStoredPublishFailed(op.topic, over.unacked(), where) }
    }

    /** The failure of [op], over [over] which the server limited to [limit]; [kind] says whether it was written before. */
    internal fun publishOverLimit(
        over: OverLimit,
        limit: Long,
        op: PublishOp,
        kind: Int,
    ): Failure {
        val why: MqttRejected =
            when (over) {
                OverLimit.MaximumQoS -> QosAboveServerMaximum(op.qos, QoS.entries[limit.toInt()])
                OverLimit.RetainAvailable -> RetainNotAvailable
                OverLimit.MaximumPacketSize ->
                    PacketAboveServerMaximum(
                        op.body.size,
                        limit,
                        LinkLimits.payloadRoom(op.body.size, op.body.payloadBytes, limit),
                    )
                OverLimit.TopicAliasMaximum -> TopicAliasAboveServerMaximum(op.body.topicAlias, limit.toInt())
                OverLimit.None, OverLimit.WildcardSubscriptions, OverLimit.SharedSubscriptions ->
                    throw IllegalStateException("a PUBLISH is never over $over")
            }
        return if (kind == MqttOutcome.RESEND_OVER_LIMIT) PublishNotResent(why) else why
    }

    /** The failure of a SUBSCRIBE or UNSUBSCRIBE [body] the machine refused for [outcome]: nothing was sent. */
    internal fun listOverLimit(
        outcome: MqttOutcome,
        body: ListBody,
    ): Failure =
        when (outcome.over) {
            OverLimit.WildcardSubscriptions -> WildcardsNotAvailable
            OverLimit.SharedSubscriptions -> SharedSubscriptionsNotAvailable
            OverLimit.MaximumPacketSize -> PacketAboveServerMaximum(body.size, outcome.limit, 0)
            OverLimit.None, OverLimit.MaximumQoS, OverLimit.RetainAvailable, OverLimit.TopicAliasMaximum ->
                throw IllegalStateException("a subscription is never over ${outcome.over}")
        }

    /** The session had no room for [op] though a caller's place was held: the count of places was wrong. [op] is not sent. */
    private fun overfull(op: ClientPublish): PublishAnswer.Over {
        op.waiter = null
        recycle(op)
        return PublishAnswer.NeverLeft(SessionOverfull(settings.limits.maxInFlightOps))
    }

    internal fun recycle(op: ClientPublish) {
        uncounted(op, op.generation(), op.countedBytes)
        op.waiter = null
        op.tracker = null
        // A message taken back gave its bytes back when it was taken back: one compare-and-set decides which of the two does.
        if (!op.claimDone()) releaseHeld(op)
        op.heldBytes = 0
        trimOrFree(op)
        owed.release()
        publishes.give(op)
    }

    // ── subscribe ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** A route for [request]: its filter encoded once, in the memory in scope. */
    context(memory: BufferFactory)
    private fun open(
        request: MqttSubscribe,
        lasts: Lasts,
    ): Route = Route(this, request, queueCapacity, EncodedTopic.encode(request.filter.withoutShare()), lasts)

    /**
     * Subscribes as [request] says. [options] are the subscription options as the server holds them (5.0's options byte
     * without the QoS bits): what a second reader of the filter must ask the same of. 3.1.1 has none, so 0. [lasts] is how long its
     * messages mean something.
     */
    suspend fun subscribe(
        request: MqttSubscribe,
        options: Int = 0,
        lasts: Lasts = Lasts.WithTheSession,
    ): CallResult<Route> {
        val route = context(transport.memory) { open(request, lasts) }
        while (true) {
            // A place first: nothing is in the table yet, so leaving here undoes nothing.
            try {
                places.acquire()
            } catch (left: CancellationException) {
                route.release()
                throw left
            }
            when (val join = book.enter(route, options)) {
                is Join.Send -> return send(route, join.held, join.asking)
                is Join.Share -> {
                    owed.release()
                    return share(route, join.held)
                }
                is Join.Wait -> {
                    owed.release()
                    try {
                        join.until.join()
                    } catch (left: CancellationException) {
                        route.release()
                        throw left
                    }
                }
                is Join.Refused -> {
                    owed.release()
                    route.release()
                    return CallResult.failed(join.failure)
                }
            }
        }
    }

    private suspend fun send(
        route: Route,
        held: Held,
        asking: Stage.Asking,
    ): CallResult<Route> {
        val body =
            try {
                subscribeBody(held)
            } catch (e: Throwable) {
                owed.release()
                val end = End.Threw(e)
                refuse(held.key, asking, end)
                asking.ask.complete(AskResult.Failed(end))
                throw e
            }
        val op = AwaitedSubscribe(this, body, route, held, asking)
        return await(op).fold({ codes ->
            val code = codes.firstOrNull() ?: 0
            if (code >= 0x80) CallResult.failed(SubscribeRefused(wire.reasons.subscribeRefusal(code))) else CallResult.ok(route)
        }, { CallResult.failed(it) })
    }

    private suspend fun share(
        route: Route,
        held: Held,
    ): CallResult<Route> {
        val stage = held.stage
        if (stage !is Stage.Asking) return CallResult.ok(route)
        val answer =
            try {
                stage.ask.await()
            } catch (left: CancellationException) {
                callerLeft(route)
                takeBackIfOrphaned(route.key, Place.Wanted)
                throw left
            }
        return when (answer) {
            is AskResult.Granted -> CallResult.ok(route)
            is AskResult.Refused -> CallResult.failed(SubscribeRefused(wire.reasons.subscribeRefusal(answer.code)))
            is AskResult.Failed -> CallResult.failed(answer.failure)
            // The lane dropped the SUBSCRIBE because nobody read the filter: a reader that waits here is one, so this is not reached.
            AskResult.Withdrawn -> CallResult.failed(End.WeFinished)
        }
    }

    /**
     * Ends [route]'s stream. The last reader of a filter sends its UNSUBSCRIBE and answers once it is answered; any other
     * reader just leaves: the broker keeps the subscription for those who remain.
     */
    suspend fun unsubscribe(route: Route): CallResult<Unit> {
        places.acquire()
        callerLeft(route)
        return when (val claim = book.claim(route.key)) {
            Claim.None -> {
                owed.release()
                CallResult.ok(Unit)
            }
            is Claim.Won -> {
                val op = AwaitedUnsubscribe(this, unsubscribeBody(claim.filter), route.key, claim.leaving)
                await(op).fold({ CallResult.ok(Unit) }, { CallResult.failed(it) })
            }
        }
    }

    /**
     * Places [op] and waits for its answer. The caller's place is freed once the answer is taken; an answer the caller
     * left before taking goes to [Awaited.answerDropped]. A subscribe whose caller leaves while it waits drops its route at once.
     */
    private suspend fun await(op: Awaited): CallResult<IntArray> {
        val answer =
            suspendCancellableCoroutine { waiter ->
                op.waiter = waiter
                waiter.invokeOnCancellation { op.callerLeft() }
                session.reserve(op, { op.ended(SessionOverfull(settings.limits.maxInFlightOps)) }, { end ->
                    op.ended(end)
                }) { seq ->
                    op.placed(session, seq)
                    session.submit(seq)
                    op.submitted()
                }
            }
        owed.release()
        return answer
    }

    internal fun releasePlace() = owed.release()

    /** How long the messages of a subscription mean something. */
    internal enum class Lasts {
        /** As long as the session, which a store keeps beyond the process. */
        WithTheSession,

        /** As long as this client: the responses to its own questions. */
        WithTheClient,
    }

    /** A reader is gone: nothing more is routed to [route], and what it holds is acknowledged. Any thread. */
    internal fun callerLeft(route: Route) {
        if (!route.leaves()) return
        withdraw(route)
        route.end(End.WeFinished)
        retire(route)
    }

    private fun withdraw(route: Route) = book.withdraw(route)

    /**
     * [route] is out of the table: its filter bytes go back on the lane (the next delivery, or the end of the run), because
     * the lane may be matching a snapshot that still holds it. Any thread.
     */
    private fun retire(route: Route) {
        while (true) {
            val now = retired.load()
            if (retired.compareAndSet(now, now + route)) break
        }
        if (laneEnded) sweep()
    }

    /** Gives back the filter bytes of every retired route. Lane, or after it ended. */
    internal fun sweep() {
        for (r in retired.exchange(emptyList())) r.release()
    }

    /**
     * Sends the UNSUBSCRIBE for [key] when it is granted and nobody reads it any more, nobody waiting for the answer. With
     * [Place.Kept], a caller's place was kept for it and is freed when it is answered, or at once when nothing is sent. With
     * [Place.Wanted] it takes a caller's place when one is free, and waits for one when none is: it is never dropped, so the
     * broker never keeps a subscription nobody reads.
     */
    internal fun takeBackIfOrphaned(
        key: String,
        place: Place,
    ) {
        when (val claim = book.claim(key)) {
            Claim.None -> if (place === Place.Kept) owed.release()
            is Claim.Won -> {
                val op = TakeBack(this, unsubscribeBody(claim.filter), key, claim.leaving)
                if (place === Place.Kept) startTakeBack(op) else owed.owe(op)
            }
        }
    }

    /** Sends [op] on the caller's place this holds; the place goes back when [op] is over. */
    private fun startTakeBack(op: TakeBack) {
        session.reserve(op, { op.ended(SessionOverfull(settings.limits.maxInFlightOps)) }, { end ->
            op.ended(end)
        }) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
    }

    /** The UNSUBSCRIBE for [leaving] is over (answered, or the session ended): the filter is gone. */
    internal fun leftBroker(
        key: String,
        leaving: Stage.Leaving,
    ) = book.left(key, leaving)

    /** The sender of [asking]'s SUBSCRIBE left before taking its answer: with the filter [granted] and nobody else reading it, it is taken back. */
    internal fun answerDropped(
        route: Route,
        granted: Boolean,
    ) {
        callerLeft(route)
        if (granted) takeBackIfOrphaned(route.key, Place.Kept) else owed.release()
    }

    /**
     * Lane: [asking]'s SUBSCRIBE of [key] is about to be written, or written again after a lost link ([sent]), with the
     * session [broker] kept. Written when somebody still reads the filter. Otherwise it is dropped: what the broker may hold
     * (a SUBSCRIBE it may have taken in, on a session it kept) is taken back with one UNSUBSCRIBE, and nothing is sent when it
     * was never written or the session is lost.
     */
    internal fun subscribeStanding(
        key: String,
        asking: Stage.Asking,
        sent: Boolean,
        broker: SessionAtBroker,
    ): Standing {
        val heard =
            when {
                // A fresh session holds nothing: neither this SUBSCRIBE's filter nor what a raise was raising.
                broker == SessionAtBroker.Lost -> Heard.NoSession
                !sent -> Heard.Never
                else -> Heard.MayHold
            }
        return withdrawIfUnread(key, asking, heard)
    }

    private fun withdrawIfUnread(
        key: String,
        asking: Stage.Asking,
        heard: Heard,
    ): Standing =
        when (val withdrawal = book.withdrawAsk(key, asking, heard)) {
            Withdrawal.StillRead -> Standing.Wanted
            Withdrawal.Gone -> {
                machines.unsubscribed(key)
                Standing.Unwanted
            }
            is Withdrawal.Restored -> {
                machines.notSubscribed(key)
                takeBackIfOrphaned(key, Place.Wanted)
                Standing.Unwanted
            }
            is Withdrawal.Unwinding -> {
                owed.owe(TakeBack(this, unsubscribeBody(withdrawal.filter), key, withdrawal.leaving))
                Standing.Unwanted
            }
        }

    /** Lane: the SUBACK for [asking]'s SUBSCRIBE of [key] carried [code]. True when it granted the filter. */
    internal fun asked(
        key: String,
        asking: Stage.Asking,
        code: Int,
    ): Boolean {
        if (code >= 0x80) {
            refuseStored(key, asking, End.PeerReset(wire.reasons.subscribeRefusal(code)))
            asking.ask.complete(AskResult.Refused(code))
            return false
        }
        book.grant(key, asking, code)
        machines.subscribed(key)
        asking.ask.complete(AskResult.Granted(code))
        return true
    }

    /**
     * The SUBSCRIBE of [asking] failed: its readers end with [end], and the filter is dropped, or, when the SUBSCRIBE only
     * raised the QoS, is held at what it was before, for the readers that had it. Answers what is still held.
     */
    private fun refuse(
        key: String,
        asking: Stage.Asking,
        end: End,
    ): Held {
        val refusal = book.refuse(key, asking)
        if (refusal !is Refusal.Dropped) return Held.Absent
        for (r in refusal.ended) {
            r.end(end)
            r.release()
        }
        if (refusal.kept !== Held.Absent) takeBackIfOrphaned(key, Place.Wanted)
        return refusal.kept
    }

    /** Lane: as [refuse], and the store forgets what was asked for: the filter is held as before, or not at all. */
    private fun refuseStored(
        key: String,
        asking: Stage.Asking,
        end: End,
    ) {
        if (refuse(key, asking, end) === Held.Absent) machines.unsubscribed(key) else machines.notSubscribed(key)
    }

    /** Lane: a fresh session holds no subscriptions: asks again for every granted filter, one SUBSCRIBE each (one identifier per SUBSCRIBE). */
    private fun askAgain(keys: List<String>) {
        for (i in keys.indices) {
            val key = keys[i]
            val asking = Stage.Asking(CompletableDeferred())
            val held = book.reask(key, asking)
            if (held === Held.Absent) continue
            val op = Resubscribing(this, subscribeBody(held), key, asking, keys.subList(i + 1, keys.size))
            session.reserve(op, {
                asked(key, asking, SESSION_FULL_CODE)
                askAgain(keys.subList(i + 1, keys.size))
            }, {}) { seq ->
                op.placed(session, seq)
                session.submit(seq)
            }
            return
        }
    }

    /** Lane: [asking]'s SUBSCRIBE was not written, for [end]: as [askFailed], and the store does not keep it. */
    internal fun notAsked(
        key: String,
        asking: Stage.Asking,
        end: Failure,
    ) {
        refuseStored(key, asking, end.asEnd())
        asking.ask.complete(AskResult.Failed(end))
    }

    /** The session ended before [asking]'s SUBSCRIBE was answered: its readers end with [end]. What the store has of the filter stays. */
    internal fun askFailed(
        key: String,
        asking: Stage.Asking,
        end: Failure,
    ) {
        refuse(key, asking, end.asEnd())
        asking.ask.complete(AskResult.Failed(end))
    }

    /** Lane: [resubscribing]'s answer is in: the next filter is asked for, then. */
    internal fun askedAgain(rest: List<String>) = askAgain(rest)

    // ── inbound, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    override fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ) = deliver(kept, topic, carries, Seq(0), ordered = false, matching(kept, topic, carries).coerceAtLeast(0))

    override fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        from: From,
    ): Reception {
        var n = matching(kept, topic, carries)
        if (machines.keepsMessages) {
            if (n == 0 && from == From.Waiting) n = catchAllOr(EXPECTED)
            if (n == EXPECTED || !takes(n, from)) return Reception.Waits
        }
        val reception = if (endsWithTheClient(n)) Reception.TakenForNow else Reception.Taken
        deliver(kept, topic, carries, seq, ordered = true, n)
        return reception
    }

    /** Whether all [n] matched subscriptions, of which there is one at least, mean nothing beyond this client. */
    private fun endsWithTheClient(n: Int): Boolean {
        for (i in 0 until n) if (matched[i]!!.lasts == Lasts.WithTheSession) return false
        return n > 0
    }

    // The delivery of each place by its slot, for [packetOf]; it may have ended, and be another message's by now. Lane only.
    private val handedAt = arrayOfNulls<Delivery>(if (machines.keepsMessages) wire.inboundWindow else 0)

    override fun packetOf(seq: Seq): PacketCopy {
        val d = handedAt[seq.raw.rem(handedAt.size).toInt()] ?: return PacketCopy.Gone
        return d.kept.borrow({ byteSegmentsOf(it).close() }, { PacketCopy.Gone }) { handle ->
            // A delivery is given its next message on this lane, so it does not change here.
            if (d.seq == seq) PacketCopy.of(byteSegmentsOf(handle), memory) else PacketCopy.Gone
        }
    }

    // ── what waits for a reader (a session with a store only) ───────────────────────────────────────────────────────

    // Set when a subscription began to read, or made room that something waits for; read by the lane before it offers what waits.
    private val look = AtomicInt(0)

    // 1 while something waits because a hand-off was full.
    private val roomWanted = AtomicInt(0)

    // The subscriptions what waits was offered to last. Lane only.
    private var offeredTo: FilterTable = book.snapshot()

    /** A subscription began to receive. Any thread. */
    internal fun readerCame() {
        if (!machines.keepsMessages) return
        look.store(1)
        session.laneWake.wake()
    }

    override fun readersChanged(): Boolean = look.load() != 0 || book.snapshot() !== offeredTo

    override fun handingOver() {
        look.store(0)
        roomWanted.store(0)
        offeredTo = book.snapshot()
        for (r in offeredTo.routes) r.turn = Route.Turn.Next
        catchAll?.turn = Route.Turn.Next
    }

    override fun holdBack(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean {
        val n = matching(kept, InboundTopic.InFrame, carries)
        behind(n)
        return n > 0
    }

    override fun isRead(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean {
        val n = matching(kept, InboundTopic.InFrame, carries)
        for (i in 0 until n) matched[i] = null
        // One that nobody asked for is not kept for anybody.
        return n != EXPECTED
    }

    /** The catch-all as the one match, or [none] when the application set none. */
    private fun catchAllOr(none: Int): Int {
        matched[0] = catchAll ?: return none
        return 1
    }

    /** Whether all [n] matched subscriptions take a message now; if one does not, it waits for all of them, and so does what comes after it. */
    private fun takes(
        n: Int,
        from: From,
    ): Boolean {
        for (i in 0 until n) {
            val r = matched[i]!!
            val isFull = !r.handoff.hasRoom() && r.handoff.endedWith() == null
            if (isFull) roomWanted.store(1)
            // One that ended meanwhile lets go of what arrives for it, as ever; what waited stays for the next.
            val gone = from == From.Waiting && r.handoff.endedWith() != null
            if (isFull || gone || r.turn == Route.Turn.Behind || (from == From.Waiting && !r.isRead)) {
                behind(n)
                return false
            }
        }
        return true
    }

    private fun behind(n: Int) {
        for (i in 0 until n) {
            matched[i]!!.turn = Route.Turn.Behind
            matched[i] = null
        }
    }

    /** [connection] says that a link was accepted, with the broker's word on the session. */
    abstract fun showConnected(session: BrokerSession)

    /** [connection] says that no link is accepted. */
    abstract fun showNotConnected()

    override fun connected(resumed: Boolean) {
        showConnected(if (resumed) BrokerSession.Kept else BrokerSession.Fresh)
        if (resumed) return
        freshSession()
        // A fresh session holds no subscriptions: ask again for every answered one, first the ones the queued operations need.
        askAgain(
            book
                .snapshot()
                .held
                .filter { it.stage === Stage.Granted && it.isWanted }
                .map { it.key }
                .sortedBy { turnOf(it).ordinal },
        )
    }

    override fun linkEnded() {
        showNotConnected()
        linkEnds.value = epoch.addAndFetch(1)
    }

    internal fun epochNow(): Int = epoch.load()

    /**
     * Lane: fills [matched] with the subscriptions [kept] is for; answers how many, or [EXPECTED] when only one of an earlier process
     * matches, whose reader has not come.
     */
    private fun matching(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ): Int {
        val bytes = kept.onlyRun()
        val layout = wire.inbound(bytes)
        if (retired.load().isNotEmpty()) sweep()
        val now = book.snapshot()
        val all = now.present
        if (matched.size <= all.size) matched = arrayOfNulls(all.size + 1)
        val at = bytes.position() + layout.topicOffset
        // 5.0 names the subscriptions a message is for: look them up (the machine's walk of the properties found them). A
        // message that names none is matched by its topic.
        val carried = if (wire.subscriptionIds == SubscriptionIds.Supported) carries.count else 0
        if (carried > 0) return routeByIds(now, carries, carried, bytes, at, layout.topicLength)
        var n = 0
        when (topic) {
            InboundTopic.InFrame -> for (r in all) if (r.matches(bytes, at, layout.topicLength)) matched[n++] = r
            is InboundTopic.Resolved -> for (r in all) if (r.matches(topic.name)) matched[n++] = r
        }
        if (n > 0) return n
        for (h in now.expected) if (h.expects(bytes, at, layout.topicLength)) return EXPECTED
        return 0
    }

    private fun deliver(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        seq: Seq,
        ordered: Boolean,
        found: Int,
    ) {
        val bytes = kept.onlyRun()
        val layout = wire.inbound(bytes)
        var n = found
        if (n == 0) {
            unmatchedCount.addAndFetch(1)
            n = catchAllOr(0)
            if (n == 0) {
                kept.close()
                if (ordered) machines.places.settle(seq, Settlement.Done)
                return
            }
        }
        val d = deliveries.take()
        d.kept.put(handleOf(kept))
        if (ordered && seq.raw >= 0 && machines.keepsMessages) handedAt[seq.raw.rem(handedAt.size).toInt()] = d
        d.seq = seq
        d.ordered = ordered
        d.layout = layout
        d.topic = topic
        if (topic is InboundTopic.Resolved) topic.retain()
        d.epoch = epoch.load()
        d.bytes = bytes
        d.from = bytes.position()
        d.length = bytes.remaining()
        d.primary = d
        d.abandoned.store(0)
        d.pending.store(n)
        for (i in 0 until n) {
            val r = matched[i]!!
            matched[i] = null
            val entry =
                if (i == 0) {
                    d
                } else {
                    // A reader's own view (ReadView) re-points at the primary's bytes: no slice per extra reader.
                    deliveries.take().also { it.primary = d }
                }
            if (!r.offer(entry)) finish(entry, failed = false)
        }
    }

    /**
     * Lane: the readers of the filters whose identifiers the first [carried] of [ids] name, once each. Allocates nothing. In a session an
     * earlier process began, an identifier may be one that process retired, for a message the server queued then: it counts only for a
     * filter the topic ([length] bytes at [at] of [bytes]) matches.
     */
    private fun routeByIds(
        now: FilterTable,
        ids: CarriedIds,
        carried: Int,
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Int {
        var n = 0
        var expected = 0
        for (i in 0 until carried) {
            val id = ids.values[i]
            if (carriedBefore(ids, id, i)) continue
            val held = now.byId(id)
            if (held.reader is Reader.Expected) {
                if (held.expects(bytes, at, length)) expected = EXPECTED
                continue
            }
            for (r in held.routes) if (!machines.stored.exists || r.matches(bytes, at, length)) matched[n++] = r
        }
        return if (n > 0) n else expected
    }

    private fun carriedBefore(
        ids: CarriedIds,
        id: Int,
        upTo: Int,
    ): Boolean {
        for (j in 0 until upTo) if (ids.values[j] == id) return true
        return false
    }

    /** One handler is done with [entry]; the last one releases the bytes and settles the place. Any thread. */
    internal fun finish(
        entry: Delivery,
        failed: Boolean,
    ) {
        val p = entry.primary
        if (failed) p.abandoned.store(1)
        if (entry !== p) {
            entry.primary = entry
            deliveries.give(entry)
        }
        if (p.pending.addAndFetch(-1) != 0) return
        val seq = p.seq
        val ordered = p.ordered
        val how = if (p.abandoned.load() != 0) Settlement.Abandoned else Settlement.Done
        p.bytes = ReadBuffer.EMPTY_BUFFER
        val resolved = p.topic
        p.topic = InboundTopic.InFrame
        if (resolved is InboundTopic.Resolved) resolved.release()
        p.kept.end { byteSegmentsOf(it).close() }
        deliveries.give(p)
        if (ordered) machines.places.settle(seq, how)
        if (roomWanted.load() != 0) readerCame()
    }

    internal fun failed(failure: HandlerFailure) {
        failures.tryEmit(failure)
    }

    internal companion object {
        const val CONTROL_PLACES = 2

        /** No number of subscriptions: the message waits for one. */
        private const val EXPECTED = -1

        /** Not a SUBACK code: the lane had no room to ask again, and the readers of that filter end as refused. */
        const val SESSION_FULL_CODE = 0x80
        private const val FAILURE_BUFFER = 64
    }
}

/** A pooled PUBLISH: resumes its waiter at the milestone asked for, moves its handle, goes back to the pool when settled. */
internal class ClientPublish(
    private val core: ClientCore<*, *>,
) : PublishOp(core.machines, core.newBody(), QoS.AtMostOnce),
    Pooled,
    Listed,
    OutgoingOp {
    override var nextFree: Pooled? = null

    @Volatile override var olderMade: Listed? = null
    override var isRetired: Retirement = Retirement.InUse

    /** What a question's PUBLISH carries, made once for each operation and used again by its next question ([RequestDesk]). */
    val question = QuestionProperties()
    override val inPool = AtomicInt(0)
    var waiter: CancellableContinuation<PublishAnswer>? = null
    var until: Until = Until.Written

    /** PUBREC's answer once it came (QoS 2): what the broker said when it had the message. Shared. */
    var pubRec: PublishState.Open.Acked = core.answers.openAcked(0)
    var tracker: PublishTracker? = null

    /** The queue's own bytes of this message: its caller's buffer is not read after the publish was placed. */
    val owned = OwnedBytes(core.memory)

    /** The topic of this use, for the outgoing list. */
    var topic: TopicName = TopicName.of("-")

    /** The generation of the use that is placed in the queue (set once its fields are final); older until then. */
    @Volatile var visibleGeneration: Long = -1

    /** The generation of the use that is counted in the outgoing totals; [NOT_COUNTED] when none is. */
    val countedUse = AtomicLong(NOT_COUNTED)
    var countedBytes: Long = 0

    /** Whether use [generation] is this operation's current one and not over. Its first write does not change that. */
    fun isUnfinished(generation: Long): Boolean {
        val word = claimWord()
        return word ushr 2 == generation && !claimOver(word)
    }

    /** Where this use is now, for a handle that names its [generation]: never another use's. */
    override fun outgoingState(generation: Long): OutgoingState {
        val word = claimWord()
        if (word ushr 2 != generation || claimOver(word)) return OutgoingState.Over
        val state: PublishState.Open =
            when (stage) {
                Stage.Queued -> if (claimWriting(word)) PublishState.Open.Sending else PublishState.Open.Queued
                Stage.Sent, Stage.Held -> PublishState.Open.Written
                Stage.Released -> pubRec
            }
        return if (isUnfinished(generation)) OutgoingState.Open(state) else OutgoingState.Over
    }

    /** [block] over a copy of the payload of use [generation] ([length] bytes), or [gone] when that use is not the one in the memory. */
    override fun <R> viewed(
        generation: Long,
        length: Int,
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R {
        // One of the two blocks runs, never both: the copy is checked against the use before and after it is made, and from then on it
        // is the block's own memory, so what happens to the message meanwhile does not change what the block sees.
        val copy: ReadBuffer
        owned.pin()
        try {
            if (!isUnfinished(generation)) return gone()
            copy = owned.copyOut(length)
            if (!isUnfinished(generation)) return gone()
        } finally {
            owned.unpin()
        }
        return block(copy)
    }

    /** What this message is counted for against the queue's bytes; 0 once given back. */
    @Volatile var heldBytes: Long = 0

    override fun ran() {
        tracker?.moved(PublishState.Open.Sending)
    }

    /** Whether the store keeps this use's message. */
    private val mayComeBack: Boolean get() = core.machines.keepsMessages && keeps == Keeps.Message

    override fun takeBack(generation: Long): Retraction {
        // Read before deciding: once this use is taken back the session may recycle the op at once.
        val bytes = heldBytes
        val handle = tracker
        val mayComeBack = mayComeBack
        if (!claimForTakeBack(generation)) return Retraction.TooLate
        core.uncounted(this, generation, bytes)
        core.giveBytes(bytes)
        // When the store keeps it, only the lane knows that the message cannot come back ([left]).
        if (!mayComeBack) handle?.moved(PublishState.Ended.Failed(PublishResult.NotSent(PublishTakenBack)))
        core.letGo(this, generation)
        return Retraction.TakenBack
    }

    override fun packet(memory: BufferFactory): ByteSegments {
        val body = body
        // A question's payload was copied before its topic was known, with no room before it.
        return if (body is HeadedBody &&
            owned.hasRoomBefore(body)
        ) {
            owned.packet(body, delivery(redelivery = false))
        } else {
            super.packet(memory)
        }
    }

    override fun packetClosed() = owned.packetClosed()

    override fun givenUp() = core.retire(this)

    override fun left(outcome: MqttOutcome) {
        // Told by [takeBack] already.
        if (!mayComeBack) tracker = null
        tell(outcome)
        if (isRetired == Retirement.InUse) core.recycle(this)
    }

    override fun milestone(outcome: MqttOutcome) {
        if (outcome.kind == MqttOutcome.RESEND_OVER_LIMIT) {
            // A QoS 2 message the new link will not take again: its caller is told now; the session keeps the op (and its packet
            // identifier, which the broker may hold) until it can be sure the broker does not.
            val over = PublishAnswer.MayHaveArrived(core.publishOverLimit(outcome.over, outcome.limit, this, outcome.kind))
            tracker?.moved(PublishState.Ended.Failed(over.unacked()))
            answer(over)
            return
        }
        if (outcome.kind == MqttOutcome.EXPIRED_AFTER_WRITE) {
            // Its caller is told now. The session sends it once more if the broker kept the session, and nobody follows that.
            val over = PublishAnswer.MayHaveArrived(MessageExpired)
            tracker?.moved(PublishState.Ended.Failed(over.unacked()))
            tracker = null
            answer(over)
            return
        }
        if (outcome.kind == MqttOutcome.WRITTEN) {
            tracker?.moved(PublishState.Open.Written)
            if (until === Until.Written) answer(PublishAnswer.Written)
            return
        }
        // PUBREC: the broker has the message. PUBREL and PUBCOMP are the client's to finish.
        pubRec = core.answers.openAcked(outcome.reason)
        tracker?.moved(pubRec)
        if (until === Until.Answered) answer(core.answers.acked(outcome.reason))
    }

    override fun settled(outcome: OpResult) {
        if (stage == Stage.Held) {
            // Its caller heard of the refusal when the link refused it; this is the session letting go of the identifier.
            core.recycle(this)
            return
        }
        tell(MqttOutcome.of(outcome))
        core.recycle(this)
    }

    private fun tell(o: MqttOutcome) {
        // After PUBREC the caller was answered Acked: an end without PUBCOMP is "not completed", not a failure to publish.
        val acked = qos == QoS.ExactlyOnce && stage == Stage.Released
        val over = core.overOf(this, o)
        when {
            over == null -> {
                tracker?.moved(
                    when (o.kind) {
                        MqttOutcome.WRITTEN -> PublishState.Open.Written
                        MqttOutcome.ACKED -> core.answers.endedAcked(o.reason)
                        else -> core.answers.completed(pubRec)
                    },
                )
                answer(if (o.kind == MqttOutcome.WRITTEN) PublishAnswer.Written else core.answers.acked(o.reason))
            }
            acked -> {
                tracker?.moved(PublishState.Ended.NotCompleted(pubRec.reason, over.why()))
                // The caller of a default-wait publish was answered at PUBREC already.
                answer(over)
            }
            else -> {
                tracker?.moved(PublishState.Ended.Failed(over.unacked()))
                answer(over)
            }
        }
    }

    override fun ended(end: Failure) {
        // Its caller is told once it is known whether the store let go of it ([left]).
        if (recording is Recording.Leaving) return
        // The session ended: a message never written is not sent, unless a later session finds it in the store; one written to a link
        // that is gone may have arrived.
        val over: PublishAnswer.Over =
            when {
                stage != Stage.Queued -> PublishAnswer.MayHaveArrived(end)
                isInStore -> PublishAnswer.InTheStore(end)
                else -> PublishAnswer.NeverLeft(end)
            }
        tracker?.moved(
            if (qos == QoS.ExactlyOnce && stage == Stage.Released) {
                PublishState.Ended.NotCompleted(pubRec.reason, end)
            } else {
                PublishState.Ended.Failed(over.unacked())
            },
        )
        answer(over)
        core.recycle(this)
    }

    private fun answer(result: PublishAnswer) {
        val w = waiter ?: return
        waiter = null
        w.resume(result)
    }

    companion object {
        const val NOT_COUNTED = -1L
    }
}

/** A SUBSCRIBE or UNSUBSCRIBE a caller waits for. Its answer holds the caller's place until the caller takes it. */
internal abstract class Awaited(
    core: ClientCore<*, *>,
    body: ListBody,
) : ListOp(core.machines, body) {
    var waiter: CancellableContinuation<CallResult<IntArray>>? = null

    /** The caller left while waiting. Any thread, also before it is in the session's queue. */
    open fun callerLeft() = Unit

    /** It is in the session's queue. On the thread that placed it. */
    open fun submitted() = Unit

    final override fun ended(end: Failure) {
        failed(end)
        answer(CallResult.failed(end), granted = false)
    }

    /** The session ended before this was answered. */
    protected open fun failed(end: Failure) = Unit

    /** Lane: it was not written, for [why], and the session goes on. */
    protected fun notWritten(why: Failure) {
        unasked(why)
        answer(CallResult.failed(why), granted = false)
    }

    /** What [notWritten] undoes. */
    protected open fun unasked(why: Failure) = failed(why)

    protected fun answer(
        result: CallResult<IntArray>,
        granted: Boolean,
    ) {
        val w = waiter ?: return
        waiter = null
        w.resume(result) { _, _, _ -> dropped(granted) }
    }

    /** The caller left before taking the answer, which still holds the caller's place. */
    protected abstract fun dropped(granted: Boolean)
}

/** [route]'s SUBSCRIBE for [key]: [asking] is what readers of the filter wait on. */
internal class AwaitedSubscribe(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val route: Route,
    held: Held,
    private val asking: Stage.Asking,
) : Awaited(core, body) {
    private val key: String = held.key
    override val files: Files =
        when (route.lasts) {
            ClientCore.Lasts.WithTheSession -> Files.Subscription(StoredSubscription(held.filter, held.qos, held.options, held.id))
            ClientCore.Lasts.WithTheClient -> Files.Nothing
        }

    private enum class Caller { Waits, Left }

    private enum class Queue { NotYet, In }

    @Volatile private var caller = Caller.Waits

    @Volatile private var queue = Queue.NotYet

    // Each writes its own word first and then reads the other's: the second of the two tells the lane, which may only give up what the
    // session has in its queue.
    override fun callerLeft() {
        core.callerLeft(route)
        caller = Caller.Left
        if (queue == Queue.In) core.subscriberLeft(this)
    }

    override fun submitted() {
        queue = Queue.In
        if (caller == Caller.Left) core.subscriberLeft(this)
    }

    /** Lane: given up before any link ran it ([ClientCore.giveUpUnread] settled its filter): what is left is what its waiter held. */
    override fun cancelled(now: Nanos) {
        waiter = null
        asking.ask.complete(AskResult.Withdrawn)
        core.sweep()
        core.placeGivenUp()
    }

    override fun standing(broker: SessionAtBroker): Standing = core.subscribeStanding(key, asking, sent, broker)

    override fun settled(outcome: OpResult) {
        if (MqttOutcome.of(outcome).kind == MqttOutcome.WITHDRAWN) {
            // Never written (again): the filter is dropped or taken back. The caller left, and its place goes back as any dropped answer's.
            asking.ask.complete(AskResult.Withdrawn)
            // The lane has this SUBSCRIBE in hand: it matches nothing, so the filter bytes of the readers that left go back now.
            core.sweep()
            answer(CallResult.failed(End.WeFinished), granted = false)
            return
        }
        val o = MqttOutcome.of(outcome)
        if (o.refusedByLimits) return notWritten(core.listOverLimit(o, body))
        if (o.kind == MqttOutcome.NOT_STORED) return notWritten(notStored())
        val granted = core.asked(key, asking, codes.firstOrNull() ?: 0)
        answer(CallResult.ok(codes), granted)
    }

    override fun failed(end: Failure) = core.askFailed(key, asking, end)

    override fun unasked(why: Failure) = core.notAsked(key, asking, why)

    override fun dropped(granted: Boolean) = core.answerDropped(route, granted)
}

/** The UNSUBSCRIBE a reader that left last waits for. */
internal class AwaitedUnsubscribe(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val key: String,
    private val leaving: Stage.Leaving,
) : Awaited(core, body) {
    // The lane has the UNSUBSCRIBE in hand: no snapshot of the lane's holds the reader's filter bytes any more.
    override fun ran() = core.sweep()

    override fun settled(outcome: OpResult) {
        val o = MqttOutcome.of(outcome)
        if (o.refusedByLimits) return notWritten(core.listOverLimit(o, body))
        core.machines.unsubscribed(key)
        core.leftBroker(key, leaving)
        answer(CallResult.ok(codes), granted = false)
    }

    override fun failed(end: Failure) = core.leftBroker(key, leaving)

    override fun dropped(granted: Boolean) = core.releasePlace()
}

/** The UNSUBSCRIBE for a filter nobody reads, on a caller's place that goes back when it is over. */
internal class TakeBack(
    private val core: ClientCore<*, *>,
    body: ListBody,
    val key: String,
    val leaving: Stage.Leaving,
) : ListOp(core.machines, body) {
    // The lane has the UNSUBSCRIBE in hand: no snapshot of the lane's holds the leavers' filter bytes any more.
    override fun ran() = core.sweep()

    override fun settled(outcome: OpResult) {
        if (!MqttOutcome.of(outcome).refusedByLimits) core.machines.unsubscribed(key)
        over()
    }

    override fun ended(end: Failure) = over()

    private fun over() {
        core.leftBroker(key, leaving)
        core.releasePlace()
    }
}

/** The lane's own SUBSCRIBE of [key] for a fresh session; the filters in [rest] are asked for after it. */
internal class Resubscribing(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val key: String,
    private val asking: Stage.Asking,
    private val rest: List<String>,
) : ListOp(core.machines, body) {
    override val turn: Turn get() = core.turnOf(key)

    override fun standing(broker: SessionAtBroker): Standing = core.subscribeStanding(key, asking, sent, broker)

    override fun settled(outcome: OpResult) {
        val o = MqttOutcome.of(outcome)
        if (o.kind == MqttOutcome.WITHDRAWN) {
            asking.ask.complete(AskResult.Withdrawn)
            core.sweep()
            core.askedAgain(rest)
            return
        }
        if (o.refusedByLimits) {
            core.notAsked(key, asking, core.listOverLimit(o, body))
        } else {
            core.asked(key, asking, codes.firstOrNull() ?: 0)
            core.takeBackIfOrphaned(key, Place.Wanted)
        }
        core.askedAgain(rest)
    }

    override fun ended(end: Failure) {
        asking.ask.complete(AskResult.Failed(end))
    }
}

/** Our DISCONNECT. */
internal class ClientDisconnect(
    machines: MqttMachines<*>,
) : DisconnectOp(machines) {
    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

/** The number a session's observed facts name it by (`mqtt#3`), process-wide. */
internal object SessionNumbers {
    private val last = AtomicLong(1)

    fun next(): Where.Session = Where.Session("mqtt#${last.incrementAndFetch()}")
}

/** What a handle that refused its publish at once takes back: nothing. */
internal object NothingToTakeBack : Retractable {
    override fun takeBack(generation: Long): Retraction = Retraction.TooLate
}

/**
 * The answers of a version's publishes, shared per success code (the version's [com.ditchoom.mqtt.connection.Reasons.successes]):
 * answering allocates nothing. Any other success-range byte allocates its answer; that is the rare path.
 */
internal class PublishAnswers(
    private val reasons: com.ditchoom.mqtt.connection.Reasons,
) {
    private val codes = reasons.successes
    private val ackReasons: Array<AckReason> = Array(codes.size) { reasons.ackReason(codes[it]) }
    private val answers: Array<PublishAnswer.Acked> = Array(codes.size) { PublishAnswer.Acked(PublishResult.Acked(ackReasons[it])) }
    private val open: Array<PublishState.Open.Acked> = Array(codes.size) { PublishState.Open.Acked(ackReasons[it]) }
    private val ended: Array<PublishState.Ended.Acked> = Array(codes.size) { PublishState.Ended.Acked(ackReasons[it]) }

    private fun index(raw: Int): Int {
        for (i in codes.indices) if (codes[i].wire == raw.toLong()) return i
        return -1
    }

    private fun reasonOf(raw: Int): AckReason = reasons.ackReason(reasons.answered(raw))

    fun acked(raw: Int): PublishAnswer.Acked {
        val i = index(raw)
        return if (i >= 0) answers[i] else PublishAnswer.Acked(PublishResult.Acked(reasonOf(raw)))
    }

    fun openAcked(raw: Int): PublishState.Open.Acked {
        val i = index(raw)
        return if (i >= 0) open[i] else PublishState.Open.Acked(reasonOf(raw))
    }

    fun endedAcked(raw: Int): PublishState.Ended.Acked {
        val i = index(raw)
        return if (i >= 0) ended[i] else PublishState.Ended.Acked(reasonOf(raw))
    }

    fun completed(pubRec: PublishState.Open.Acked): PublishState.Ended.Completed = PublishState.Ended.Completed(pubRec.reason)
}

/** Drains an observer's lane on [Dispatchers.Default]: never inline in the offering call; what the observer throws reaches that thread's uncaught route. */
internal object ObserverDrains : DrainStart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("mqtt-observer"))

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }
}
