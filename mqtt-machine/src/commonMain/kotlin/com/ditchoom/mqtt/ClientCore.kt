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
import com.ditchoom.mqtt.machine.SubscriptionIds
import com.ditchoom.mqtt.machine.Wire
import com.ditchoom.mqtt.onlyRun
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.SubAckReason
import com.ditchoom.mqtt.v5.SubscriptionOptions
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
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
    private val table = AtomicReference(FilterTable.Empty)
    private val nextId = AtomicInt(0)
    private val epoch = AtomicInt(0)
    private val queueCapacity = wire.inboundWindow
    private var matched = arrayOfNulls<Route>(4)

    // Lane: the Subscription Identifiers of the PUBLISH being routed.
    private val carriedIds = IntArray(MAX_CARRIED_IDS)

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

    /** The SUBSCRIBE that asks for [held]: its filter at its QoS and options, and (5.0) its Subscription Identifier. */
    abstract fun subscribeBody(held: Held): ListBody

    abstract fun unsubscribeBody(filter: TopicFilter): ListBody

    /** [request]'s options as the server holds them: what a second reader of the filter must ask the same of. 3.1.1 has none. */
    abstract fun heldOptions(request: MqttSubscribe): SubscriptionOptions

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
                val over = table.exchange(FilterTable.Empty)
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

    /** How a reader that wants a filter is let in. */
    private sealed interface Join {
        /** The first reader of the filter, or one raising its QoS: it sends the SUBSCRIBE that [asking] waits on. */
        class Send(
            val held: Held,
            val asking: Stage.Asking,
        ) : Join

        /** Joins [held]: granted already, or asked and waiting for its answer. Nothing is sent. */
        class Share(
            val held: Held,
        ) : Join

        /** Waits for [until], then asks again: the filter is being given up, or a lower-QoS SUBSCRIBE is still out. */
        class Wait(
            val until: Job,
        ) : Join

        class Refused(
            val failure: MqttRejected,
        ) : Join
    }

    private class Step(
        val table: FilterTable,
        val join: Join,
    )

    /** What the last reader leaving a filter holds: the UNSUBSCRIBE it must send, or nothing. */
    private sealed interface Claim {
        object None : Claim

        class Won(
            val filter: TopicFilter,
            val leaving: Stage.Leaving,
        ) : Claim
    }

    suspend fun subscribe(request: MqttSubscribe): CallResult<MqttSubscription> {
        val route = context(transport.memory) { open(request) }
        while (true) {
            // A place first: nothing is in the table yet, so leaving here undoes nothing.
            try {
                places.acquire()
            } catch (left: CancellationException) {
                route.release()
                throw left
            }
            when (val join = enter(route)) {
                is Join.Send -> return send(route, join.held, join.asking)
                is Join.Share -> {
                    places.release()
                    return share(route, join.held)
                }
                is Join.Wait -> {
                    places.release()
                    try {
                        join.until.join()
                    } catch (left: CancellationException) {
                        route.release()
                        throw left
                    }
                }
                is Join.Refused -> {
                    places.release()
                    route.release()
                    return CallResult.failed(join.failure)
                }
            }
        }
    }

    /** Puts [route] in the table, as its filter's first reader or as one more. Any thread. */
    private fun enter(route: Route): Join {
        val options = heldOptions(route.request)
        while (true) {
            val now = table.load()
            val step = admit(now, now.find(route.key), route, options)
            if (table.compareAndSet(now, step.table)) return step.join
        }
    }

    private fun admit(
        now: FilterTable,
        held: Held,
        route: Route,
        options: SubscriptionOptions,
    ): Step {
        val request = route.request
        if (held === Held.Absent) {
            val asking = Stage.Asking(CompletableDeferred())
            val fresh = Held(request.filter, options, freeId(now), request.qos, asking, arrayOf(route), Prior.None)
            return Step(now.swap(Held.Absent, fresh), Join.Send(fresh, asking))
        }
        val stage = held.stage
        if (stage is Stage.Leaving) return Step(now, Join.Wait(stage.done))
        if (held.options != options) return Step(now, Join.Refused(FilterHeldWithOtherOptions(request.filter)))
        val joined = held.plus(route)
        val covered = request.qos.level <= held.qos.level
        return when (stage) {
            is Stage.Asking -> if (covered) Step(now.swap(held, joined), Join.Share(joined)) else Step(now, Join.Wait(stage.ask))
            Stage.Granted ->
                if (covered) {
                    Step(now.swap(held, joined), Join.Share(joined))
                } else {
                    // The broker keeps one subscription per filter: asking again at the higher QoS replaces it.
                    val asking = Stage.Asking(CompletableDeferred())
                    val raised = joined.with(stage = asking, qos = request.qos, prior = Prior.Was(held.with(prior = Prior.None)))
                    Step(now.swap(held, raised), Join.Send(raised, asking))
                }
            is Stage.Leaving -> Step(now, Join.Wait(stage.done))
        }
    }

    /** An identifier no [Held] of [now] has, 1 to 268,435,455 (§3.8.2.1.2), counting up so a retired one is not reused soon. */
    private fun freeId(now: FilterTable): Int {
        while (true) {
            val id = (nextId.incrementAndFetch() and Int.MAX_VALUE) % MAX_SUBSCRIPTION_ID + 1
            if (!now.inUse(id)) return id
        }
    }

    private suspend fun send(
        route: Route,
        held: Held,
        asking: Stage.Asking,
    ): CallResult<MqttSubscription> {
        val body =
            try {
                subscribeBody(held)
            } catch (e: Throwable) {
                places.release()
                val end = End.Threw(e)
                refuse(held.key, asking, end)
                asking.ask.complete(AskResult.Failed(end))
                throw e
            }
        val op = AwaitedSubscribe(this, body, route, held.key, asking)
        return await(op).fold({ codes ->
            val code = codes.firstOrNull() ?: 0
            if (code >= 0x80) CallResult.failed(SubscribeRefused(SubAckReason.of(code))) else CallResult.ok(route)
        }, { CallResult.failed(it) })
    }

    private suspend fun share(
        route: Route,
        held: Held,
    ): CallResult<MqttSubscription> {
        val stage = held.stage
        if (stage !is Stage.Asking) return CallResult.ok(route)
        val answer =
            try {
                stage.ask.await()
            } catch (left: CancellationException) {
                callerLeft(route)
                takeBackIfOrphaned(route.key, Place.Lane)
                throw left
            }
        return when (answer) {
            is AskResult.Granted -> CallResult.ok(route)
            is AskResult.Refused -> CallResult.failed(SubscribeRefused(SubAckReason.of(answer.code)))
            is AskResult.Failed -> CallResult.failed(answer.failure)
        }
    }

    /**
     * Ends [route]'s stream. The last reader of a filter sends its UNSUBSCRIBE and answers once it is answered; any other
     * reader just leaves: the broker keeps the subscription for those who remain.
     */
    suspend fun unsubscribe(route: Route): CallResult<Unit> {
        places.acquire()
        callerLeft(route)
        return when (val claim = claim(route.key)) {
            Claim.None -> {
                places.release()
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

    /** A reader is gone: nothing more is routed to [route], and what it holds is acknowledged. Any thread. */
    internal fun callerLeft(route: Route) {
        withdraw(route)
        route.end(End.WeFinished)
        retire(route)
    }

    private fun withdraw(route: Route) {
        while (true) {
            val now = table.load()
            val held = now.find(route.key)
            if (held.routes.none { it === route }) return
            if (table.compareAndSet(now, now.swap(held, held.minus(route)))) return
        }
    }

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
     * Takes [key]'s filter for leaving when it is granted and no reader is left: exactly one caller wins, and a reader that
     * comes after waits for the UNSUBSCRIBE to be answered. Any thread.
     */
    private fun claim(key: String): Claim {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held === Held.Absent || held.routes.isNotEmpty() || held.stage !== Stage.Granted) return Claim.None
            val leaving = Stage.Leaving(CompletableDeferred())
            if (table.compareAndSet(now, now.swap(held, held.with(stage = leaving)))) return Claim.Won(held.filter, leaving)
        }
    }

    /**
     * Sends the UNSUBSCRIBE for [key] when it is granted and nobody reads it any more, nobody waiting for the answer. With
     * [Place.Caller], a caller's place was kept for it and is freed when it is answered, or at once when nothing is sent.
     */
    internal fun takeBackIfOrphaned(
        key: String,
        place: Place,
    ) {
        when (val claim = claim(key)) {
            Claim.None -> if (place === Place.Caller) places.release()
            is Claim.Won -> {
                val op = TakeBack(this, unsubscribeBody(claim.filter), key, claim.leaving, place)
                session.reserve(op, { leftBroker(key, claim.leaving, restore = true, place) }, { _ ->
                    leftBroker(key, claim.leaving, restore = false, place)
                }) { seq ->
                    op.placed(session, seq)
                    session.submit(seq)
                }
            }
        }
    }

    /** The UNSUBSCRIBE for [leaving] is over (answered, or the session ended, or it never fitted): the filter is gone, or back. */
    internal fun leftBroker(
        key: String,
        leaving: Stage.Leaving,
        restore: Boolean,
        place: Place,
    ) {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== leaving) break
            val next = if (restore) held.with(stage = Stage.Granted) else Held.Absent
            if (table.compareAndSet(now, now.swap(held, next))) break
        }
        leaving.done.complete(Unit)
        if (place === Place.Caller) places.release()
    }

    /** The sender of [asking]'s SUBSCRIBE left before taking its answer: with the filter [granted] and nobody else reading it, it is taken back. */
    internal fun answerDropped(
        route: Route,
        granted: Boolean,
    ) {
        callerLeft(route)
        if (granted) takeBackIfOrphaned(route.key, Place.Caller) else places.release()
    }

    /** Lane: the SUBACK for [asking]'s SUBSCRIBE of [key] carried [code]. True when it granted the filter. */
    internal fun asked(
        key: String,
        asking: Stage.Asking,
        code: Int,
    ): Boolean {
        if (code >= 0x80) {
            refuse(key, asking, End.PeerReset(SubAckReason.of(code)))
            asking.ask.complete(AskResult.Refused(code))
            return false
        }
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== asking) break
            if (table.compareAndSet(now, now.swap(held, held.with(stage = Stage.Granted, prior = Prior.None)))) break
        }
        asking.ask.complete(AskResult.Granted(code))
        return true
    }

    /**
     * The SUBSCRIBE of [asking] failed: its readers end with [end], and the filter is dropped, or, when the SUBSCRIBE only
     * raised the QoS, is held at what it was before, for the readers that had it.
     */
    private fun refuse(
        key: String,
        asking: Stage.Asking,
        end: End,
    ) {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== asking) return
            val before = held.prior
            val refused: List<Route>
            val next: Held
            if (before is Prior.Was) {
                refused = held.routes.filter { r -> before.held.routes.none { it === r } }
                next =
                    before.held.with(
                        routes =
                            before.held.routes
                                .filter { r -> held.routes.any { it === r } }
                                .toTypedArray(),
                    )
            } else {
                refused = held.routes.asList()
                next = Held.Absent
            }
            if (table.compareAndSet(now, now.swap(held, next))) {
                for (r in refused) {
                    r.end(end)
                    r.release()
                }
                if (next !== Held.Absent) takeBackIfOrphaned(key, Place.Lane)
                return
            }
        }
    }

    /** Lane: a fresh session holds no subscriptions: asks again for every granted filter, one SUBSCRIBE each (one identifier per SUBSCRIBE). */
    private fun askAgain(keys: List<String>) {
        for (i in keys.indices) {
            val key = keys[i]
            val asking = Stage.Asking(CompletableDeferred())
            val held = reask(key, asking)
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

    /** [key]'s filter, now asking again as [asking]; [Held.Absent] when it is not granted with readers (any more). */
    private fun reask(
        key: String,
        asking: Stage.Asking,
    ): Held {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held === Held.Absent || held.stage !== Stage.Granted || held.routes.isEmpty()) return Held.Absent
            val again = held.with(stage = asking)
            if (table.compareAndSet(now, now.swap(held, again))) return again
        }
    }

    /** Lane: [resubscribing]'s answer is in: the next filter is asked for, then. */
    internal fun askedAgain(rest: List<String>) = askAgain(rest)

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
        // A fresh session holds no subscriptions: ask again for every answered one.
        askAgain(
            table
                .load()
                .held
                .filter { it.stage === Stage.Granted && it.routes.isNotEmpty() }
                .map { it.key },
        )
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
        val now = table.load()
        val all = now.routes
        if (matched.size < all.size) matched = arrayOfNulls(all.size)
        var n = 0
        // 5.0 names the subscriptions a message is for: look them up. A message that names none is matched by its topic.
        val carried = if (wire.subscriptionIds == SubscriptionIds.Supported) wire.subscriptionIds(bytes, layout, carriedIds) else 0
        if (carried > 0) {
            n = routeByIds(now, carried)
        } else {
            val at = bytes.position() + layout.topicOffset
            when (topic) {
                InboundTopic.InFrame -> for (r in all) if (r.matches(bytes, at, layout.topicLength)) matched[n++] = r
                is InboundTopic.Resolved -> for (r in all) if (r.matches(topic.name)) matched[n++] = r
            }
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

    /** Lane: the readers of the filters whose identifiers [carried] of [carriedIds] name, once each. Allocates nothing. */
    private fun routeByIds(
        now: FilterTable,
        carried: Int,
    ): Int {
        var n = 0
        for (i in 0 until carried) {
            val id = carriedIds[i]
            if (carriedBefore(id, i)) continue
            for (r in now.byId(id).routes) matched[n++] = r
        }
        return n
    }

    private fun carriedBefore(
        id: Int,
        upTo: Int,
    ): Boolean {
        for (j in 0 until upTo) if (carriedIds[j] == id) return true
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

        /** §3.8.2.1.2: a Subscription Identifier is 1 to 268,435,455. */
        const val MAX_SUBSCRIPTION_ID = 268_435_455

        /** More identifiers than this on one PUBLISH are routed by topic: a broker names one per overlapping filter. */
        const val MAX_CARRIED_IDS = 16

        /** Not a SUBACK code: the lane had no room to ask again, and the readers of that filter end as refused. */
        const val SESSION_FULL_CODE = 0x80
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
internal abstract class Awaited(
    core: ClientCore<*>,
    body: ListBody,
) : ListOp(core.machines, body) {
    var waiter: CancellableContinuation<CallResult<IntArray>>? = null

    /** The caller left while waiting. */
    open fun callerLeft() = Unit

    final override fun ended(end: Failure) {
        failed(end)
        answer(CallResult.failed(end), granted = false)
    }

    /** The session ended before this was answered. */
    protected open fun failed(end: Failure) = Unit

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
    private val core: ClientCore<*>,
    body: ListBody,
    private val route: Route,
    private val key: String,
    private val asking: Stage.Asking,
) : Awaited(core, body) {
    override fun callerLeft() = core.callerLeft(route)

    override fun settled(outcome: OpResult) {
        val granted = core.asked(key, asking, codes.firstOrNull() ?: 0)
        answer(CallResult.ok(codes), granted)
    }

    override fun failed(end: Failure) {
        asking.ask.complete(AskResult.Failed(end))
    }

    override fun dropped(granted: Boolean) = core.answerDropped(route, granted)
}

/** The UNSUBSCRIBE a reader that left last waits for. */
internal class AwaitedUnsubscribe(
    private val core: ClientCore<*>,
    body: ListBody,
    private val key: String,
    private val leaving: Stage.Leaving,
) : Awaited(core, body) {
    // The lane has the UNSUBSCRIBE in hand: no snapshot of the lane's holds the reader's filter bytes any more.
    override fun ran() = core.sweep()

    override fun settled(outcome: OpResult) {
        core.leftBroker(key, leaving, restore = false, Place.Lane)
        answer(CallResult.ok(codes), granted = false)
    }

    override fun failed(end: Failure) = core.leftBroker(key, leaving, restore = false, Place.Lane)

    override fun dropped(granted: Boolean) = core.releasePlace()
}

/** The UNSUBSCRIBE for a filter nobody reads: on the lane's own room, or on a caller's place that [place] frees when it is answered. */
internal class TakeBack(
    private val core: ClientCore<*>,
    body: ListBody,
    private val key: String,
    private val leaving: Stage.Leaving,
    private val place: Place,
) : ListOp(core.machines, body) {
    override fun settled(outcome: OpResult) = core.leftBroker(key, leaving, restore = false, place)

    override fun ended(end: Failure) = core.leftBroker(key, leaving, restore = false, place)
}

/** The lane's own SUBSCRIBE of [key] for a fresh session; the filters in [rest] are asked for after it. */
internal class Resubscribing(
    private val core: ClientCore<*>,
    body: ListBody,
    private val key: String,
    private val asking: Stage.Asking,
    private val rest: List<String>,
) : ListOp(core.machines, body) {
    override fun settled(outcome: OpResult) {
        core.asked(key, asking, codes.firstOrNull() ?: 0)
        core.takeBackIfOrphaned(key, Place.Lane)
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
private val SessionNumbers = AtomicLong(1)
