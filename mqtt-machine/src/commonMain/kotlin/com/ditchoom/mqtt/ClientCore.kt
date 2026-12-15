@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.core.EncodedTopic
import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.machine.DisconnectOp
import com.ditchoom.mqtt.machine.InboundTopic
import com.ditchoom.mqtt.machine.ListBody
import com.ditchoom.mqtt.machine.ListOp
import com.ditchoom.mqtt.machine.MqttMachines
import com.ditchoom.mqtt.machine.MqttOutcome
import com.ditchoom.mqtt.machine.PublishBody
import com.ditchoom.mqtt.machine.PublishOp
import com.ditchoom.mqtt.machine.Wire
import com.ditchoom.mqtt.onlyRun
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.SubAckReason
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Session
import com.ditchoom.sansio.call.SessionStates
import com.ditchoom.sansio.call.rules
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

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
internal abstract class ClientCore<C>(
    private val transport: Transport,
    internal val wire: Wire<C>,
    internal val settings: MqttSettings,
) : com.ditchoom.mqtt.machine.Inbound {
    init {
        if (settings.limits.maxInFlightOps <= CONTROL_PLACES) throw InFlightTooFew(settings.limits.maxInFlightOps)
    }

    internal val states = SessionStates()
    internal val machines =
        MqttMachines(
            wire,
            settings.limits,
            this,
            settings.connAckWithin,
            settings.peer.rules(Where.Session("mqtt#${SessionNumbers.incrementAndFetch()}")),
            transport.memory,
        )
    internal val session: Session = Session(machines, settings.limits, settings.reconnect, states, settings.peer.observer)

    /** Callers' places; the last [CONTROL_PLACES] are the lane's own (SUBSCRIBE again, DISCONNECT). */
    private val places = Semaphore(settings.limits.maxInFlightOps - CONTROL_PLACES)
    private val publishes = Pool { ClientPublish(this) }
    private val deliveries = Pool { Delivery() }
    private val routes = AtomicReference<Array<Route>>(emptyArray())
    private val epoch = AtomicInt(0)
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

    abstract fun newBody(): PublishBody

    /** Resets [body] (one [newBody] made) to this publish; throws, changing nothing, for a topic that cannot be sent. */
    abstract fun reset(
        body: PublishBody,
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        properties: PublishProperties,
    )

    abstract fun subscribeBody(requests: List<MqttSubscribe>): ListBody

    abstract fun unsubscribeBody(filter: TopicFilter): ListBody

    // ── running ─────────────────────────────────────────────────────────────────────────────────────────────────────

    suspend fun run(): SessionClosed =
        coroutineScope {
            val unmatched = settings.unmatched
            val catchAll =
                when (unmatched) {
                    Unmatched.AckAndCount -> null
                    is Unmatched.To -> context(transport.memory) { open(MqttSubscribe(TopicFilter.of("#"), QoS.ExactlyOnce)) }
                }
            this@ClientCore.catchAll = catchAll
            val helper =
                if (catchAll != null && unmatched is Unmatched.To) {
                    launch { catchAll.readEach { unmatched.handler.unmatched(it) } }
                } else {
                    null
                }
            var last: End = End.WeFinished
            try {
                val closed = session.runOn(transport)
                last = closed.last.asEnd()
                closed
            } catch (e: Throwable) {
                // Our own code threw on the lane: the routes end as the session's waiters did, never as a clean end.
                if (e !is CancellationException) last = End.Threw(e)
                throw e
            } finally {
                for (r in routes.exchange(emptyArray())) {
                    r.end(last)
                    r.release()
                }
                catchAll?.end(last)
                catchAll?.release()
                laneEnded = true
                sweep()
                helper?.cancel()
            }
        }

    fun close() {
        session.close(settings.closeWithin, EndCode.None)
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
     */
    suspend fun publish(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Milestone,
        properties: PublishProperties,
    ): CallResult<Published> {
        if (!reaches(qos, until)) throw MilestoneOutOfReach(qos, until)
        if (until !== PublishState.Queued || !places.tryAcquire()) {
            return publishSuspending(topic, payload, qos, retain, until, properties)
        }
        val op = publishes.take()
        try {
            reset(op.body, topic, payload, qos, retain, properties)
        } catch (e: Throwable) {
            places.release()
            publishes.give(op)
            throw e
        }
        op.reuse(op.body, qos)
        op.until = until
        return place(op)?.let { CallResult.failed(it) } ?: QUEUED
    }

    private suspend fun publishSuspending(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Milestone,
        properties: PublishProperties,
    ): CallResult<Published> {
        val op = ready(topic, payload, qos, retain, properties)
        if (until === PublishState.Queued) {
            op.until = until
            return place(op)?.let { CallResult.failed(it) } ?: QUEUED
        }
        return suspendCancellableCoroutine { waiter ->
            op.waiter = waiter
            op.until = until
            val ended = place(op)
            if (ended != null) waiter.resume(CallResult.failed(ended))
        }
    }

    suspend fun publishTracked(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        properties: PublishProperties,
    ): PublishHandle {
        val op = ready(topic, payload, qos, retain, properties)
        val tracker = MutableStateFlow<PublishState>(PublishState.Queued)
        op.tracker = tracker
        op.until = PublishState.Queued
        place(op)?.let { failed -> tracker.value = PublishState.Failed(failed) }
        return PublishHandle(tracker)
    }

    /** A pooled op holding this publish, and a caller's place for it. */
    private suspend fun ready(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        properties: PublishProperties,
    ): ClientPublish {
        val op = publishes.take()
        try {
            reset(op.body, topic, payload, qos, retain, properties)
            op.reuse(op.body, qos)
            places.acquire()
        } catch (e: Throwable) {
            publishes.give(op)
            throw e
        }
        return op
    }

    /** Reserves and submits [op]; answers the failure when the session has ended for good, else null. */
    private fun place(op: ClientPublish): Failure? =
        session.reserve(op, { throw IllegalStateException("a caller's place was granted but the session is full") }, { end ->
            op.waiter = null
            recycle(op)
            end
        }) { seq ->
            op.placed(session, seq)
            session.submit(seq)
            null
        }

    internal fun recycle(op: ClientPublish) {
        op.waiter = null
        op.tracker = null
        places.release()
        publishes.give(op)
    }

    // ── subscribe ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** A route for [request]: its filter encoded once, in the memory in scope. */
    context(memory: BufferFactory)
    private fun open(request: MqttSubscribe): Route =
        Route(this, request, queueCapacity, EncodedTopic.encode(request.filter.withoutShare()))

    suspend fun subscribe(request: MqttSubscribe): CallResult<MqttSubscription> {
        val route = context(transport.memory) { open(request) }
        // Matched before SUBSCRIBE leaves: a retained message may follow the SUBACK in the same read.
        while (true) {
            val now = routes.load()
            if (routes.compareAndSet(now, now + route)) break
        }
        try {
            places.acquire()
        } catch (left: CancellationException) {
            callerLeft(route)
            throw left
        }
        val op = AwaitedList(this, subscribeBody(listOf(request)), route)
        val answer = await(op)
        return answer.fold({ codes ->
            val code = codes.firstOrNull() ?: 0
            if (code >= 0x80) {
                CallResult.failed(SubscribeRefused(SubAckReason.of(code)))
            } else {
                CallResult.ok(route)
            }
        }, { CallResult.failed(it) })
    }

    suspend fun unsubscribe(route: Route): CallResult<Unit> {
        places.acquire()
        val op = AwaitedList(this, unsubscribeBody(route.filter), route)
        op.unsubscribing = true
        return await(op).fold({ CallResult.ok(Unit) }, { CallResult.failed(it) })
    }

    /**
     * Places [op] and waits for its answer. The caller's place is freed once the answer is taken; an answer the caller
     * left before taking goes to [answerDropped]. A subscribe whose caller leaves while it waits drops its route at once.
     */
    private suspend fun await(op: AwaitedList): CallResult<IntArray> {
        val answer =
            suspendCancellableCoroutine { waiter ->
                op.waiter = waiter
                if (!op.unsubscribing) waiter.invokeOnCancellation { callerLeft(op.route) }
                session.reserve(op, { throw IllegalStateException("a caller's place was granted but the session is full") }, { end ->
                    op.ended(end)
                }) { seq ->
                    op.placed(session, seq)
                    session.submit(seq)
                }
            }
        places.release()
        return answer
    }

    internal fun releasePlace() = places.release()

    /** A subscribe's caller left: nothing more is routed to [route], and what it holds is acknowledged. Any thread. */
    private fun callerLeft(route: Route) {
        drop(route)
        route.end(End.WeFinished)
        retire(route)
    }

    /**
     * [route] is out of the routes: its filter bytes go back on the lane (the next delivery, or the end of the run), because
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
    private fun sweep() {
        for (r in retired.exchange(emptyList())) r.release()
    }

    /**
     * The caller left before taking [route]'s answer, which still holds the caller's place. The place is freed, or, when
     * the SUBACK [granted] the filter, carries the UNSUBSCRIBE that takes it back. Any thread.
     */
    internal fun answerDropped(
        route: Route,
        granted: Boolean,
    ) {
        callerLeft(route)
        if (!granted) {
            places.release()
            return
        }
        val op = TakeBack(this, unsubscribeBody(route.filter))
        session.reserve(op, { throw IllegalStateException("a caller's place was kept but the session is full") }, {
            places.release()
        }) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
    }

    /** Lane: [route]'s SUBSCRIBE was answered with [code]; true when it granted the filter. */
    internal fun subscribed(
        route: Route,
        code: Int,
    ): Boolean {
        if (code >= 0x80) {
            drop(route)
            route.end(End.PeerReset(SubAckReason.of(code)))
            route.release()
            return false
        }
        if (route.stage == Route.PENDING) route.stage = Route.ACTIVE
        return true
    }

    /** Lane: [route]'s UNSUBSCRIBE is being sent; nothing more is routed to it. */
    internal fun unsubscribing(route: Route) {
        drop(route)
        route.end(End.WeFinished)
        route.release()
    }

    private fun drop(route: Route) {
        while (true) {
            val now = routes.load()
            val i = now.indexOf(route)
            if (i < 0) return
            if (routes.compareAndSet(now, Array(now.size - 1) { if (it < i) now[it] else now[it + 1] })) return
        }
    }

    // ── inbound, on the lane ────────────────────────────────────────────────────────────────────────────────────────

    override fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
    ) = deliver(kept, topic, Seq(0), ordered = false)

    override fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
    ) = deliver(kept, topic, seq, ordered = true)

    override fun connected(resumed: Boolean) {
        if (resumed) return
        // A fresh session holds no subscriptions: ask again for every answered one, in one SUBSCRIBE.
        val active = routes.load().filter { it.stage == Route.ACTIVE }
        if (active.isEmpty()) return
        val op = Resubscribing(this, subscribeBody(active.map { it.request }), active)
        session.reserve(op, {}, {}) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
    }

    override fun linkEnded() {
        epoch.addAndFetch(1)
    }

    internal fun epochNow(): Int = epoch.load()

    private fun deliver(
        kept: ByteSegments,
        topic: InboundTopic,
        seq: Seq,
        ordered: Boolean,
    ) {
        val bytes = kept.onlyRun()
        val layout = wire.inbound(bytes)
        if (retired.load().isNotEmpty()) sweep()
        val all = routes.load()
        if (matched.size < all.size) matched = arrayOfNulls(all.size)
        val at = bytes.position() + layout.topicOffset
        var n = 0
        when (topic) {
            InboundTopic.InFrame -> for (r in all) if (r.matches(bytes, at, layout.topicLength)) matched[n++] = r
            is InboundTopic.Resolved -> for (r in all) if (r.matches(topic.name)) matched[n++] = r
        }
        if (n == 0) {
            unmatchedCount.addAndFetch(1)
            val catchAll = catchAll
            if (catchAll == null) {
                kept.close()
                if (ordered) machines.settle(seq, Settlement.Done)
                return
            }
            matched[n++] = catchAll
        }
        val d = deliveries.take()
        d.kept = handleOf(kept)
        d.seq = seq
        d.ordered = ordered
        d.layout = layout
        d.topic = topic
        if (topic is InboundTopic.Resolved) topic.retain()
        d.epoch = epoch.load()
        d.bytes = bytes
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
                    deliveries.take().also {
                        it.primary = d
                        it.bytes = bytes.slice()
                    }
                }
            if (!r.offer(entry)) finish(entry, failed = false)
        }
    }

    /** One handler is done with [entry]; the last one releases the bytes and settles the place. Any thread. */
    internal fun finish(
        entry: Delivery,
        failed: Boolean,
    ) {
        val p = entry.primary
        if (failed) p.abandoned.store(1)
        if (entry !== p) {
            entry.bytes = ReadBuffer.EMPTY_BUFFER
            entry.primary = entry
            deliveries.give(entry)
        }
        if (p.pending.addAndFetch(-1) != 0) return
        val seq = p.seq
        val ordered = p.ordered
        val how = if (p.abandoned.load() != 0) Settlement.Abandoned else Settlement.Done
        val kept = byteSegmentsOf(p.kept)
        p.kept = 0L
        p.bytes = ReadBuffer.EMPTY_BUFFER
        val resolved = p.topic
        p.topic = InboundTopic.InFrame
        if (resolved is InboundTopic.Resolved) resolved.release()
        deliveries.give(p)
        kept.close()
        if (ordered) machines.settle(seq, how)
    }

    internal fun failed(failure: HandlerFailure) {
        failures.tryEmit(failure)
    }

    internal companion object {
        const val CONTROL_PLACES = 2
        private const val FAILURE_BUFFER = 64
        private val QUEUED: CallResult<Published> = CallResult.ok(Published.of(PublishState.Queued, 0))

        fun reaches(
            qos: QoS,
            until: Milestone,
        ): Boolean =
            when (until) {
                PublishState.Queued, PublishState.Written -> true
                PublishState.Acked -> qos == QoS.AtLeastOnce
                PublishState.Received, PublishState.Completed -> qos == QoS.ExactlyOnce
            }
    }
}

/** A pooled PUBLISH: resumes its waiter at the milestone asked for, moves its handle, goes back to the pool when settled. */
internal class ClientPublish(
    private val core: ClientCore<*>,
) : PublishOp(core.machines, core.newBody(), QoS.AtMostOnce),
    Pooled {
    override var nextFree: Pooled? = null
    var waiter: CancellableContinuation<CallResult<Published>>? = null
    var until: Milestone = PublishState.Written
    var tracker: MutableStateFlow<PublishState>? = null

    override fun ran() {
        tracker?.value = PublishState.Sending
    }

    override fun milestone(outcome: MqttOutcome) {
        val reached = if (outcome.kind == MqttOutcome.WRITTEN) PublishState.Written else PublishState.Received
        tracker?.value = reached
        if (reached === until) answer(ok(reached, outcome.reason))
    }

    override fun settled(outcome: OpResult) {
        val o = MqttOutcome.of(outcome)
        val state: PublishState =
            when (o.kind) {
                MqttOutcome.WRITTEN -> PublishState.Written
                MqttOutcome.ACKED -> PublishState.Acked
                MqttOutcome.COMPLETED -> PublishState.Completed
                MqttOutcome.REFUSED -> PublishState.Failed(PublishRefused(PubAckReason.of(o.reason)))
                else -> PublishState.Failed(SessionDiscarded)
            }
        tracker?.value = state
        if (state is PublishState.Failed) answer(CallResult.failed(state.failure)) else answer(ok(state as Milestone, o.reason))
        core.recycle(this)
    }

    override fun ended(end: Failure) {
        tracker?.value = PublishState.Failed(end)
        answer(CallResult.failed(end))
        core.recycle(this)
    }

    private fun ok(
        milestone: Milestone,
        reason: Int,
    ): CallResult<Published> = okCache(Published.of(milestone, reason))

    private fun answer(result: CallResult<Published>) {
        val w = waiter ?: return
        waiter = null
        w.resume(result)
    }

    private companion object {
        /** One shared success per [Published] value (they are shared too): answering allocates nothing. */
        fun okCache(p: Published): CallResult<Published> =
            if (p.reason.raw == 0 || p.reason.raw == 0x10) {
                OK[slot(p)]
            } else {
                CallResult.ok(p)
            }

        private val MILESTONES =
            arrayOf(PublishState.Queued, PublishState.Written, PublishState.Acked, PublishState.Received, PublishState.Completed)
        private val OK =
            Array(MILESTONES.size * 2) {
                CallResult.ok(Published.of(MILESTONES[it / 2], if (it % 2 == 0) 0 else 0x10))
            }

        private fun slot(p: Published): Int = MILESTONES.indexOf(p.milestone) * 2 + (if (p.reason.raw == 0) 0 else 1)
    }
}

/** A SUBSCRIBE or UNSUBSCRIBE a caller waits for. Its answer holds the caller's place until the caller takes it. */
internal class AwaitedList(
    private val core: ClientCore<*>,
    body: ListBody,
    internal val route: Route,
) : ListOp(core.machines, body) {
    var waiter: CancellableContinuation<CallResult<IntArray>>? = null
    var unsubscribing = false

    override fun ran() {
        if (unsubscribing) core.unsubscribing(route)
    }

    override fun settled(outcome: OpResult) {
        val granted = !unsubscribing && core.subscribed(route, codes.firstOrNull() ?: 0)
        answer(CallResult.ok(codes), granted)
    }

    override fun ended(end: Failure) = answer(CallResult.failed(end), granted = false)

    private fun answer(
        result: CallResult<IntArray>,
        granted: Boolean,
    ) {
        val w = waiter ?: return
        waiter = null
        w.resume(result) { _, _, _ -> core.answerDropped(route, granted) }
    }
}

/** The UNSUBSCRIBE for a grant whose caller left before taking it, on that caller's place. */
internal class TakeBack(
    private val core: ClientCore<*>,
    body: ListBody,
) : ListOp(core.machines, body) {
    override fun settled(outcome: OpResult) = core.releasePlace()

    override fun ended(end: Failure) = core.releasePlace()
}

/** The lane's own SUBSCRIBE for a fresh session: every answered subscription, again. */
internal class Resubscribing(
    private val core: ClientCore<*>,
    body: ListBody,
    private val routes: List<Route>,
) : ListOp(core.machines, body) {
    override fun settled(outcome: OpResult) {
        for (i in routes.indices) core.subscribed(routes[i], codes.getOrElse(i) { 0 })
    }

    override fun ended(end: Failure) = Unit
}

/** Our DISCONNECT. */
internal class ClientDisconnect(
    machines: MqttMachines<*>,
) : DisconnectOp(machines) {
    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

/** The number a session's observed facts name it by (`mqtt#3`), process-wide. */
private val SessionNumbers = AtomicLong(1)
