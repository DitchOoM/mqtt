@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.AfterViolation
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.Forgetting
import com.ditchoom.mqtt.connection.From
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.ListBody
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.PacketCopy
import com.ditchoom.mqtt.connection.PublishBody
import com.ditchoom.mqtt.connection.Readers
import com.ditchoom.mqtt.connection.Reception
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.RestoredPublish
import com.ditchoom.mqtt.connection.SessionAtServer
import com.ditchoom.mqtt.connection.StaleSession
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.mqtt.connection.Unread
import com.ditchoom.mqtt.connection.Wire
import com.ditchoom.mqtt.connection.after
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.Session
import com.ditchoom.sansio.call.SessionStates
import com.ditchoom.sansio.call.rules
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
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
            CONTROL_PLACES,
        )
    internal val session: Session =
        Session(machines, settings.limits, settings.reconnect, states, settings.peer.observer).also { machines.serve(it) }

    /** Callers' places; the last [CONTROL_PLACES] are the lane's own (SUBSCRIBE again, DISCONNECT). */
    internal val places = Semaphore(settings.limits.maxInFlightOps - CONTROL_PLACES)

    init {
        val now = transport.clock.now()
        for (op in machines.restored) op.placedBefore(now)
        // What an earlier process left has places already.
        val left = machines.stored.outbound.size + machines.stored.sent.size
        repeat(left) { check(places.tryAcquire()) { "the machines let $left stored messages in" } }
    }

    override fun restoredIsOver() = owed.release()

    override fun restoredIsGivenUp() {
        givenUp++
    }

    internal val answers = PublishAnswers(wire.reasons)
    internal val made = Made<ClientPublish>()
    internal val publishes = Pool { ClientPublish(this).also { made.add(it) } }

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
    internal fun counted(op: ClientPublish) {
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
    internal val heldBytes = AtomicLong(0)

    /** The bytes of every message in the queue now: what [com.ditchoom.sansio.Limits.maxQueuedSendBytes] bounds. */
    internal fun queuedBytes(): Long = heldBytes.load()

    internal val offlineNow: PublishAnswer.Over = PublishAnswer.NeverLeft(OfflineNow)
    internal val memory: BufferFactory get() = transport.memory
    internal val deliveries = Pool { Delivery() }
    internal val book =
        FilterBook().also {
            it.restore(
                machines.stored.subscriptions.map { s ->
                    s.what
                },
                machines.stored.dropped.map { s -> s.what },
            )
        }
    internal val kept = KeptBook(this)
    internal val keptSession = KeptSession(kept)

    // UNSUBSCRIBEs for filters nobody reads, waiting for a caller's place to be free.
    internal val owed = Owed<TakeBack>(places) { startTakeBack(it) }
    internal val epoch = AtomicInt(0)

    /** The count of links that ended, as a flow: a caller waiting for a place leaves when it moves. */
    internal val linkEnds = MutableStateFlow(0)
    internal val queueCapacity = wire.inboundWindow
    internal var matched = arrayOfNulls<Route>(4)

    // Made when the session runs (it needs the connection's memory for its filter): before the first link, so before any delivery.
    @Volatile internal var catchAll: Route? = null

    // Routes nothing matches against any more, waiting for the lane to give their filter bytes back.
    internal val retired = AtomicReference<List<Route>>(emptyList())

    // The lane is over: a route retired now has nobody matching against it.
    @Volatile internal var laneEnded = false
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
    internal fun before(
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
            var forHandlers = Duration.ZERO
            val extra = beside(this)
            kept.oweAgain()
            try {
                val closed = session.runOn(dialled(this))
                last = closed.last.asEnd()
                // Nobody asked for a close if the plan gave up: its handlers have as long as at a close.
                forHandlers = settings.closeWithin
                finished(sessionAfter(closed.last))
                closed
            } catch (e: Throwable) {
                // Our own code threw on the lane: the routes end as the session's waiters did, never as a clean end.
                if (e !is CancellationException) last = End.Threw(e)
                finished(sessionLeft(if (e is CancellationException) WhyRemains.Cut else WhyRemains.Failed(last)))
                throw e
            } finally {
                closeHandlers(
                    when (closeAsk.load()) {
                        is CloseAsk.Away -> settings.closeWithin
                        CloseAsk.NotYet -> forHandlers
                        // No later run asks what was handled.
                        is CloseAsk.ForGood -> Duration.ZERO
                    },
                )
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
                kept.over(last)
                // After a throw of our own on the lane nothing more is asked of it.
                if (last !is End.Threw) withContext(NonCancellable) { lastHandlers() }
                helper?.cancel()
                extra?.cancel()
                // Whoever waits to hear what became of the session is told, though the lane did not get to say.
                (closeAsk.load() as? CloseAsk.ForGood)?.over?.complete(AtEnd.Told(ForgetOutcome.MayRemain(WhyRemains.Cut)))
                laneOver.complete(Unit)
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

    /** Whether the client was asked to go: when (the transport's clock) and within what limit, as the first one asked. */
    internal sealed interface CloseAsk {
        object NotYet : CloseAsk

        /** Asked to go. */
        sealed class Asked(
            at: Nanos,
            val within: Duration,
        ) : CloseAsk {
            val until: Nanos = Nanos(at.raw + within.inWholeNanoseconds.coerceIn(0, Long.MAX_VALUE - at.raw))
        }

        /** [Mqtt.close]: away; the broker keeps the session unless the settings say it does not outlive the client. */
        class Away(
            at: Nanos,
            within: Duration,
        ) : Asked(at, within)

        /** [Mqtt.endSession]: for good. [result] is what every call of it answers; [over] what became of the session at the broker, once the lane is over. */
        class ForGood(
            at: Nanos,
            within: Duration,
        ) : Asked(at, within) {
            val result = CompletableDeferred<SessionEnd>()
            val over = CompletableDeferred<AtEnd>()
        }
    }

    internal val closeAsk = AtomicReference<CloseAsk>(CloseAsk.NotYet)

    /** Completed when the lane is over, whichever way it ended. */
    internal val laneOver = CompletableDeferred<Unit>()

    // When the client is over whatever its handlers do ([lastHandlers]): the strictest close counts.
    private val handlersUntil = MutableStateFlow(Long.MAX_VALUE)

    // Complete once no handler is at work and none can begin.
    private val handlersOver = CompletableDeferred<Unit>()

    override fun handlersQuiet() {
        handlersOver.complete(Unit)
    }

    /** With a store no further message is handed to a handler from now on, and those that began have [within] to finish. */
    private fun closeHandlers(within: Duration) {
        if (!machines.keepsMessages) return
        val now = transport.clock.now()
        handlersUntil.update { minOf(it, now.after(within)) }
        machines.handlers.close(now, within)
    }

    /**
     * The handlers that are still at work when the lane is over (the link was lost, or none was there to wait on, or DISCONNECT did not wait
     * any longer): what they handled within the close's limit is stored before the store is closed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun lastHandlers() {
        if (!machines.keepsMessages) return
        if (!machines.handlers.isQuiet) {
            coroutineScope {
                val limit = launch { handlersUntil.mapLatest { transport.clock.waitUntil(Nanos(it)) }.first() }
                select {
                    handlersOver.onAwait { }
                    limit.onJoin { }
                }
                limit.cancel()
            }
        }
        machines.handledAfterTheEnd()
    }

    /** Whether close was not asked yet. */
    private fun isOpen(): Boolean = closeAsk.load() === CloseAsk.NotYet

    /** What is known of the session at the broker once this client is over: [None] when the broker can hold none. */
    internal sealed interface AtEnd {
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
        // The app that leaves for good makes the broker forget by what its version has, whatever the store or the session policy says.
        val forgetting = if (ask is CloseAsk.ForGood) wire.endsSessionBy else wire.forgetting
        if (ask.within <= Duration.ZERO) return sessionLeft(WhyRemains.Cut, ask)
        val late = transport.clock.now().raw >= ask.until.raw
        val orderly = last === End.WeFinished && machines.atServer.goodbye == SessionAtServer.Goodbye.Said
        val again = forgetting == Forgetting.ByCleanConnect && machines.atServer.atBroker == SessionAtServer.AtBroker.MayHold
        return when {
            orderly && again && !late -> AtEnd.Told(forgetByCleanConnect(ask.until))
            orderly || late -> sessionLeft(WhyRemains.NotInTime, ask)
            last === End.WeFinished -> sessionLeft(WhyRemains.NoLink, ask)
            else -> sessionLeft(WhyRemains.Failed(last), ask)
        }
    }

    /** What the broker holds of the session when nothing more is said to it: [why], unless the app asked for a kept one. */
    private fun sessionLeft(
        why: WhyRemains,
        ask: CloseAsk = closeAsk.load(),
    ): AtEnd =
        when (machines.atServer.atBroker) {
            SessionAtServer.AtBroker.Nothing -> AtEnd.None
            SessionAtServer.AtBroker.ToldToForget -> AtEnd.Told(ForgetOutcome.Forgotten)
            SessionAtServer.AtBroker.MayHold ->
                AtEnd.Told(
                    ForgetOutcome.MayRemain(
                        if (ask !is CloseAsk.ForGood &&
                            machines.atServer.keptAsAsked()
                        ) {
                            WhyRemains.KeptAsAsked
                        } else {
                            why
                        },
                    ),
                )
        }

    /** The settings' observer, and what the transport's own config observes, a flight recorder for one, are told a fact of MQTT's. */
    private inline fun tellOf(make: () -> Fact) {
        Watch.of(settings.peer.observer, drains).tell { make() }
        transport.watch().tell { make() }
    }

    /** The session at the broker is known: the observer is told, and so is the app that is waiting to hear it ([Mqtt.endSession]). */
    private fun finished(end: AtEnd) {
        tell(end)
        (closeAsk.load() as? CloseAsk.ForGood)?.over?.complete(end)
    }

    private fun tell(end: AtEnd) {
        when (end) {
            AtEnd.None -> Unit
            // The observer's contract: facts reach it on its own delivery job, never on this coroutine's thread.
            is AtEnd.Told -> tellOf { MqttSessionLeft(end.outcome, where) }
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
        // An app that ends its session for good is leaving already, and says its goodbye itself once the store has forgotten the session.
        // One word decides between the two: whichever comes second finds the other.
        val away = CloseAsk.Away(transport.clock.now(), within)
        if (!closeAsk.compareAndSet(CloseAsk.NotYet, away) && closeAsk.load() is CloseAsk.ForGood) return
        leave(within, ClientDisconnect(machines))
    }

    /** The session ends: [op] is the goodbye, said on the link if there is one. */
    internal fun leave(
        within: Duration,
        op: ClientDisconnect,
    ) {
        // The next run is to know what was handled in this one; there is none when the session ends for good.
        if (closeAsk.load() !is CloseAsk.ForGood) closeHandlers(within)
        session.close(within, EndCode.None)
        // No link, so no goodbye and nothing to wait for: the dial in progress is abandoned. (A link not yet answered by CONNACK has a
        // machine: it keeps its limit.)
        if (!machines.hasLink() && states.state.value is SessionState.Connecting) dialPendingClose?.invoke()
        session.reserve(op, {}, {}) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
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

    internal class LinkDropped : RuntimeException()

    // SUBSCRIBEs whose caller left before they were written, as far as it knew: the lane looks at each at the end of its next pass.
    internal val leavers = AtomicReference<List<AwaitedSubscribe>>(emptyList())

    // The places of messages the session gave up in this pass. Lane only.
    internal var givenUp = 0

    // The session frees the slot of a message it gave up after telling it so, and a caller let in before that would find no slot free.
    override fun passEnded() {
        giveUpUnread()
        kept.pass()
        while (givenUp > 0) {
            givenUp--
            owed.release()
        }
    }

    override fun restoredEnded(
        op: RestoredPublish,
        outcome: MqttOutcome,
    ) {
        val over = overOf(op, outcome) ?: return
        tellOf { MqttStoredPublishFailed(op.topic, op.key, over.unacked(), where) }
    }

    /** How long the messages of a subscription mean something. */
    internal enum class Lasts {
        /** As long as the session, which a store keeps beyond the process. */
        WithTheSession,

        /** As long as this client: the responses to its own questions. */
        WithTheClient,
    }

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
        val lasts = if (endsWithTheClient(n)) Lasts.WithTheClient else Lasts.WithTheSession
        deliver(kept, topic, carries, seq, ordered = true, n, lasts)
        return if (lasts == Lasts.WithTheClient) Reception.TakenForNow else Reception.Taken
    }

    // The delivery of each place by its slot, for [packetOf]; it may have ended, and be another message's by now. Lane only.
    internal val handedAt = arrayOfNulls<Delivery>(if (machines.keepsMessages) wire.inboundWindow else 0)

    override fun packetOf(seq: Seq): PacketCopy {
        val d = handedAt[seq.raw.rem(handedAt.size).toInt()] ?: return PacketCopy.Gone
        return d.kept.borrow({ byteSegmentsOf(it).close() }, { PacketCopy.Gone }) { handle ->
            // A delivery is given its next message on this lane, so it does not change here.
            if (d.seq == seq) PacketCopy.of(byteSegmentsOf(handle), memory) else PacketCopy.Gone
        }
    }

    // ── what waits for a reader (a session with a store only) ───────────────────────────────────────────────────────

    // Set when a subscription began to read, or made room that something waits for; read by the lane before it offers what waits.
    internal val look = AtomicInt(0)

    // 1 while something waits because a hand-off was full.
    internal val roomWanted = AtomicInt(0)

    // The subscriptions what waits was offered to last. Lane only.
    private var offeredTo: FilterTable = book.snapshot()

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

    override fun readersOf(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Readers {
        var n = matching(kept, InboundTopic.InFrame, carries)
        if (n == 0) n = catchAllOr(EXPECTED)
        if (n <= 0) return Readers.None
        val present = book.snapshot().present
        var readers = Readers.None
        var isNamed = present.size < CATCH_ALL
        for (i in 0 until n) {
            val r = matched[i]!!
            matched[i] = null
            val at = if (r === catchAll) CATCH_ALL else present.indexOfFirst { it === r }
            if (at < 0) isNamed = false else readers += Readers.at(at)
        }
        return if (isNamed) readers else Readers.None
    }

    override fun tableChanged(): Boolean = book.snapshot() !== offeredTo

    override fun readersWithRoom(wanted: Readers): Readers {
        var open = Readers.None
        val present = offeredTo.present
        for (at in 0 until minOf(present.size, CATCH_ALL)) if (at in wanted && hasRoomFor(present[at])) open += Readers.at(at)
        val all = catchAll
        if (all != null && CATCH_ALL in wanted && hasRoomFor(all)) open += Readers.at(CATCH_ALL)
        return open
    }

    /** Whether [r] takes a message that waited now; if it has no reader, it will say when it has room. */
    private fun hasRoomFor(r: Route): Boolean {
        if (r.handoff.endedWith() != null || !r.isRead) return false
        if (r.handoff.hasRoom()) return true
        roomWanted.store(1)
        return false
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

    // ── what waits, counted ─────────────────────────────────────────────────────────────────────────────────────────

    override fun waits(
        packet: ByteSegments,
        at: StoredAt,
    ): Unread = kept.waits(packet, at)

    override fun mostUnread(): MostUnread = kept.most()

    override fun dropStored(entry: Long) = kept.stored(entry)

    override fun dropLost(entry: Long) = kept.lost(entry)

    override fun committed() = kept.committed()

    init {
        // Last: everything the count of what an earlier process left asks is there.
        if (machines.keepsMessages) kept.opened()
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

    override fun identifiersReleased(count: Int) = tellOf { MqttIdentifiersReleased(count, where) }

    override fun releaseNotAnswered(tries: Int) = tellOf { MqttReleaseNotAnswered(tries, where) }

    override fun linkEnded() {
        showNotConnected()
        linkEnds.value = epoch.addAndFetch(1)
    }

    internal companion object {
        const val CONTROL_PLACES = 2

        /** No number of subscriptions: the message waits for one. */
        const val EXPECTED = -1

        /** The position of the catch-all among the readers of [Readers]: after those of the table, which has fewer. */
        const val CATCH_ALL = Readers.MAX - 1

        /** Not a SUBACK code: the lane had no room to ask again, and the readers of that filter end as refused. */
        const val SESSION_FULL_CODE = 0x80
        private const val FAILURE_BUFFER = 64
    }
}
