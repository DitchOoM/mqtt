package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.LeavingTransport
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.OneConnect
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.PeerRules
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Unretired
import kotlinx.coroutines.CoroutineScope
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * Where inbound PUBLISHes go. Called on the lane: queue the message for the handler and return; never block, never run
 * user code here. Whoever takes a [Kept] releases it once.
 */
internal interface Inbound {
    /**
     * A QoS 0 PUBLISH, whole, at the start of [kept], with its [topic] and the Subscription Identifiers it [carries] (valid
     * for this call only). Nothing is acknowledged.
     */
    fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    )

    /**
     * A QoS 1/2 PUBLISH, whole, at the start of [kept], with its [topic] and the Subscription Identifiers it [carries] (valid
     * for this call only), holding place [seq]. Its acknowledgement leaves
     * after [MqttMachines.settle] and every earlier place's, in arrival order.
     */
    fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    )

    /** A CONNACK accepted the link; [resumed] when the server kept the session (Session Present). */
    fun connected(resumed: Boolean)

    /** The link ended: places not yet retired are dropped (their messages are redelivered on a resumed session). */
    fun linkEnded()

    /** A pass of the lane is over, on a link or without one. */
    fun passEnded() = Unit
}

/** More in-flight operations than distinct packet identifiers can name. */
internal class InFlightOverIds(
    val asked: Int,
) : IllegalArgumentException() {
    override val message: String get() = "at most ${MqttMachines.MAX_IN_FLIGHT} operations in flight, not $asked"
}

/**
 * The MQTT session's state that outlives a link, and the factory of its per-link machines. Lane-confined except
 * [settle], [lag] and the [MqttOp] entry points, which the session's callers use from any thread.
 */
internal class MqttMachines<C>(
    internal val wire: Wire<C>,
    /** The session's federal limits: the same value given to its [Session]. */
    internal val limits: com.ditchoom.sansio.Limits,
    internal val inbound: Inbound,
    internal val connAckWithin: Duration,
    /** How long a link we left may take to end: the settings' limit for a close. */
    internal val closeWithin: Duration,
    /** What the app lets the server get away with, and who is told; strict, telling nobody, by default. */
    internal val rules: PeerRules<MqttViolation> = PeerRules.strict(),
    /** The transport's memory: what the links' machines make their own bytes in (a Topic Alias mapping). */
    internal val memory: BufferFactory,
) : MachineFactory {
    /** The send queue's capacity: a power of two holding every place the session can have. */
    private val places: Int = 1 shl (Int.SIZE_BITS - (limits.maxInFlightOps - 1).countLeadingZeroBits())

    init {
        if (limits.maxInFlightOps > MAX_IN_FLIGHT) throw InFlightOverIds(limits.maxInFlightOps)
    }

    // ── outbound, across links (lane) ───────────────────────────────────────────────────────────────────────────────

    /** Ops by packet identifier: the session's slot plus one, and the session numbers slots under twice the in-flight limit. */
    internal val byId = arrayOfNulls<MqttOp>(2 * limits.maxInFlightOps)
    private val queue = arrayOfNulls<MqttOp>(places)
    private var queueHead = 0
    internal var queued = 0
        private set
    private var stamps = 0L

    // What the current link's server limits us to; None while no link is up. Written on the lane, read from any thread.
    private val serverLimits = AtomicLong(LinkLimits.None.raw)

    /** What the server of the link that is up limits calls to, [LinkLimits.None] when no link is: refuses nothing. Any thread. */
    internal fun limitsNow(): LinkLimits = LinkLimits(serverLimits.load())

    /** The link is up with [limits] (its CONNACK), or is over ([LinkLimits.None]). Lane only. */
    internal fun linkLimits(limits: LinkLimits) = serverLimits.store(limits.raw)

    // 1 while a link is Live (CONNACK accepted, not yet ending); written on the lane, read from any thread.
    private val linkUp = AtomicInt(0)

    /** Whether a link is Live now: CONNACK accepted and the link not ending. Before the first CONNACK, between links and while a link is being replaced it is false. Any thread. */
    internal fun online(): Boolean = linkUp.load() == 1

    /** The link is Live (its CONNACK was accepted) or is not (it is ending or ended). Lane only. */
    internal fun linkLive(live: Boolean) = linkUp.store(if (live) 1 else 0)

    // ── what the broker may hold of this client (lane) ──────────────────────────────────────────────────────────────

    /** Whether a link of this client was ever accepted: until one was, this client holds no state a broker could be keeping for it. */
    internal var accepted: Accepted = Accepted.Never
        private set

    /** The Clean Start the next CONNECT asks for: the policy's first one until a link is accepted, then its later one, [SessionStart.Clean] after a CONNACK that contradicted what we hold. */
    internal var connectStart: SessionStart = wire.firstStart
        private set

    /** A link was accepted: the session is as the CONNACK said, and the next CONNECT asks as configured. */
    internal fun accept() {
        accepted = Accepted.Once
        atBroker = if (wire.outlivesLink(connectStart)) AtBroker.MayHold else AtBroker.Nothing
        connectStart = wire.laterStart
    }

    /** A CONNACK said Session Present for a session we do not hold: the next CONNECT starts clean ([MQTT-3.2.2-4]). */
    internal fun startOver() {
        atBroker = AtBroker.MayHold
        connectStart = SessionStart.Clean
    }

    internal enum class Accepted { Never, Once }

    /** What the broker holds of this client id once the link is gone, as far as this client can know. */
    internal enum class AtBroker {
        Nothing,

        /** A CONNECT that asked for a session to be kept was written, or a CONNACK said that one is present. */
        MayHold,

        /** As [MayHold], and an orderly DISCONNECT said to keep it no longer (5.0, Session Expiry Interval 0). */
        ToldToForget,
    }

    internal var atBroker: AtBroker = AtBroker.Nothing
        private set
    private var beforeConnect: AtBroker = AtBroker.Nothing

    /** Whether the last link that came up ended with our DISCONNECT. */
    internal enum class Goodbye { NotSaid, Said }

    internal var goodbye: Goodbye = Goodbye.NotSaid
        private set

    /** The CONNECT is written: from here on the broker may have it, CONNACK or not. */
    internal fun connecting() {
        beforeConnect = atBroker
        if (wire.outlivesLink(connectStart)) atBroker = AtBroker.MayHold
    }

    /** A CONNACK refused the CONNECT: it made no session, and what there was before it is unchanged. */
    internal fun refused() {
        atBroker = beforeConnect
    }

    /** Our orderly DISCONNECT is written on a link that was accepted. */
    internal fun saidGoodbye() {
        goodbye = Goodbye.Said
        if (atBroker == AtBroker.MayHold && wire.forgetting == Forgetting.InDisconnect) atBroker = AtBroker.ToldToForget
    }

    /** Whether the broker may hold a session because this client asked, by its own choice, for one that is kept. */
    internal fun keptAsAsked(): Boolean = wire.forgetting == Forgetting.Never && wire.outlivesLink(wire.laterStart)

    /** Whether the link that ended last is to be replaced at once by the next one of the same connect. */
    internal enum class Link { Final, Replaced }

    /** What becomes of the link that is up, or was up last: [Link.Replaced] once its machine said so. */
    internal var link: Link = Link.Final
        private set

    /** What the session has left to do with the link that is up ([LeavableLink]). Lane only. */
    internal var leaving: Leaving = Leaving.No

    /** The link that is up ends here, and the next one of the same connect takes its place ([OneConnect]). */
    internal fun replaceLink() {
        link = Link.Replaced
        goodbye = Goodbye.Said
    }

    /** The dial that ended with [end] made no link that reached a machine of ours: [end] is why, not how an earlier link of the connect ended. */
    internal fun notReached(end: Failure) {
        verdict = Verdict.Set(fromLink(end))
        goodbye = Goodbye.NotSaid
        this.link = Link.Final
    }

    // ── inbound, across links (lane) ────────────────────────────────────────────────────────────────────────────────
    internal lateinit var ring: OrderedRing
        private set
    internal val handled = HandledRecord()

    // ── what the peer may and may not do (lane) ─────────────────────────────────────────────────────────────────────

    /** Packet identifiers any operation of this session ever used: an ack for one that is free is late, not unknown. */
    internal val used = IdSet()

    // ── how the last link ended, as the machine saw it (lane) ───────────────────────────────────────────────────────
    private var verdict: Verdict = Verdict.Unset
    internal lateinit var session: Session
        private set

    // ── delivery lag, published at each retire, read from any thread ────────────────────────────────────────────────
    private val lagVersion = AtomicLong(0)
    private val lagCount = AtomicLong(0)
    private val lagSince = AtomicLong(0)

    /**
     * A handler finished with place [seq]: [Settlement.Done], or [Settlement.Abandoned] (acknowledged with a failure). Any thread.
     * A QoS 2 place dropped with its link is still answered: see [Orphan].
     */
    fun settle(
        seq: Seq,
        how: Settlement,
    ): Settle {
        val settled = ring.settle(seq, how)
        return if (settled == Settle.Superseded) settleOrphan(seq.raw, how) else settled
    }

    // ── QoS 2 handlers that outlived their link ─────────────────────────────────────────────────────────────────────

    /** Written on the lane only (copy on write), read from any thread. */
    @Volatile private var orphans: Array<Orphan> = NO_ORPHANS

    /** The number the ring gives the next place it retires or drops: it counts from 0, in order. Lane only. */
    internal var headSeq = 0L

    internal fun orphan(id: Int): Orphan? {
        for (o in orphans) if (o.id == id) return o
        return null
    }

    /**
     * Lane: a redelivery of [orphan]'s message, whose handler started on an earlier link and has not finished (or finished since).
     * The handler does not run again. A place is reserved for the redelivery, which the handler's settle answers; when it has
     * settled already, the redelivery is acknowledged from that. False when the window is full.
     */
    internal fun adopt(
        orphan: Orphan,
        payload: Int,
        now: Nanos,
    ): Boolean {
        // This link's redelivery already waits for it.
        if (Orphan.isLinked(orphan.state.load())) return true
        return reserve(payload, now, { false }) { seq ->
            // The handler finished first: answer from what it said.
            orphan.adopt(seq.raw) { how -> ring.settle(seq, how) }
            true
        }
    }

    /** Lane: nothing is owed for [id] any more. */
    internal fun forgetOrphan(id: Int) {
        if (orphans.any { it.id == id }) orphans = orphans.filter { it.id != id }.toTypedArray()
    }

    /** Lane: the server let go of [id] (PUBREL). An orphan a place of this link waits on stays: its handler's settle is that place's. */
    internal fun released(id: Int) {
        handled[id] = HandledRecord.NONE
        if (orphans.any { it.id == id && !Orphan.isLinked(it.state.load()) }) forgetOrphan(id)
    }

    internal fun forgetOrphans() {
        orphans = NO_ORPHANS
    }

    // The payload of each unretired place, by its number, and the number the ring gives the next one: which places a link leaves open. Lane only.
    private val placed = IntArray(wire.inboundWindow)
    private var nextSeq = 0L

    /** Lane: reserves the ring's next place for the message [payload] names (identifier, then QoS from bit 16). */
    internal inline fun <R> reserve(
        payload: Int,
        now: Nanos,
        full: () -> R,
        reserved: (Seq) -> R,
    ): R =
        ring.reserve(payload.toLong(), now, full) { seq ->
            placed[(seq.raw % placed.size).toInt()] = payload
            nextSeq = seq.raw + 1
            reserved(seq)
        }

    /** Lane: the ring's oldest place, of message [id], was settled [how] and is retired: its record says so, and nothing else is owed. */
    internal fun retired(
        id: Int,
        how: Settlement,
    ) {
        headSeq++
        forgetOrphan(id)
        handled[id] = if (how == Settlement.Abandoned) HandledRecord.ABANDONED else HandledRecord.DONE
    }

    /**
     * Lane: the link ended: drops every unretired place, oldest first; [each] runs right after a place was dropped. Every open QoS 2
     * place has its [Orphan] listed, and waiting, before the first place is dropped: a handler that settles during the drop is either
     * in time for its place or finds the orphan, never neither.
     */
    internal inline fun dropPlaces(each: (id: Int, qos: Int, was: Unretired) -> Unit) {
        ownPlaces()
        ring.reset { payload, was ->
            headSeq++
            val id = (payload and 0xFFFF).toInt()
            if (was != Unretired.Open) forgetOrphan(id)
            each(id, ((payload ushr 16) and 3).toInt(), was)
        }
    }

    /** Lane: gives every unretired QoS 2 place an open [Orphan]: the one it was reserved for, or a new one. */
    internal fun ownPlaces() {
        val before = orphans
        val made = ArrayList<Orphan>()
        for (seq in headSeq until nextSeq) {
            val payload = placed[(seq % placed.size).toInt()]
            if ((payload ushr 16) and 3 != QoS.ExactlyOnce.level) continue
            if (before.none { it.answers(seq) }) made += Orphan(payload and 0xFFFF, seq)
        }
        if (made.isNotEmpty()) orphans = before + made
        for (o in before) o.linkEnded()
    }

    /**
     * Lane: what the record of [id] says once its place was dropped with its link: a handled message is recorded (its redelivery is
     * acknowledged from the record), an open QoS 1 one is forgotten (its redelivery runs the handler again, at least once), an open
     * QoS 2 one is still being handled: its handler runs once, and its late settle answers the redelivery (see [Orphan]).
     */
    internal fun dropped(
        id: Int,
        qos: Int,
        was: Unretired,
    ) {
        handled[id] =
            when {
                was == Unretired.Done -> HandledRecord.DONE
                was == Unretired.Abandoned -> HandledRecord.ABANDONED
                qos == QoS.ExactlyOnce.level -> HandledRecord.IN_PROGRESS
                else -> HandledRecord.NONE
            }
    }

    private fun settleOrphan(
        old: Long,
        how: Settlement,
    ): Settle {
        val o = orphans.firstOrNull { it.old == old } ?: return Settle.Superseded
        return o.settle(how) { place -> ring.settle(Seq(place), how) }
    }

    /**
     * How far handlers are behind: [none] when every delivered QoS 1/2 message is acknowledged, else [behind] with how
     * many are not and since when the oldest waits. A snapshot from the last retire. Any thread; lock-free.
     */
    inline fun <R> lag(
        none: () -> R,
        behind: (unretired: Int, oldestSince: Nanos) -> R,
    ): R {
        while (true) {
            val v = lagVersionNow()
            if (v and 1L != 0L) continue
            val count = lagCountNow()
            val since = lagSinceNow()
            if (lagVersionNow() != v) continue
            return if (count == 0L) none() else behind(count.toInt(), Nanos(since))
        }
    }

    @PublishedApi internal fun lagVersionNow(): Long = lagVersion.load()

    @PublishedApi internal fun lagCountNow(): Long = lagCount.load()

    @PublishedApi internal fun lagSinceNow(): Long = lagSince.load()

    /** Publishes the ring's lag at [now]. Lane only. */
    internal fun publishLag(now: Nanos) {
        val count = ring.lag(now, { 0L }, { n, _ -> n.toLong() })
        val since = ring.lag(now, { 0L }, { _, oldest -> now.raw - oldest.inWholeNanoseconds })
        if (count == lagCount.load() && since == lagSince.load()) return
        lagVersion.addAndFetch(1)
        lagCount.store(count)
        lagSince.store(since)
        lagVersion.addAndFetch(1)
    }

    // ── MachineFactory ──────────────────────────────────────────────────────────────────────────────────────────────

    // ── what runs the links, and what a recording must know ─────────────────────────────────────────────────────────

    private val linksIn = AtomicReference<LinksIn>(LinksIn.Unsaid)

    private sealed interface LinksIn {
        object Unsaid : LinksIn

        class Scope(
            val scope: CoroutineScope,
        ) : LinksIn
    }

    /** The scope a link goes on in after the session has left it ([LeavingTransport]): the client's own run. Said before the session runs. */
    internal fun runsLinksIn(scope: CoroutineScope) = linksIn.store(LinksIn.Scope(scope))

    /** What one dial of the session is, beyond one link of [to]: the one place that says it, for a live session and for a replay. */
    override fun transport(to: Transport): Transport {
        val kept = to.replay()
        if (kept is Replaying.On) keepIn(kept)
        val links = linksIn.load()
        return when {
            wire.afterViolation == AfterViolation.SayWhy && links is LinksIn.Scope -> LeavingTransport(to, this, links.scope)
            wire.staleSession == StaleSession.Wiped -> OneConnect(to, this)
            else -> to
        }
    }

    private val events = AtomicReference<LaneEvents>(LaneEvents.Off)

    /** What this session's recording is; asked when a call is saved in it. */
    internal val saving: LaneEvents get() = events.load()

    /** The session's inputs are kept in [replaying], and with them what its callers made the lane do. */
    internal fun keepIn(replaying: Replaying.On) = events.store(LaneEvents.On(replaying) { session.driven.at })

    /** A replay: [standings] says what the recorded lane was answered. */
    internal fun recall(standings: LaneEvents.Again) = events.store(standings)

    /** Lane: whether [op] is to be written, asked just before it is; the answer depends on who still reads its filter, so a recording has it. */
    internal fun standing(
        op: ListOp,
        broker: SessionAtBroker,
    ): Standing = events.load().standing(op, broker)

    /** The session these machines are for, before it runs: an offline pass comes before the first link's machine. */
    internal fun serve(session: Session) {
        this.session = session
    }

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine {
        if (!::ring.isInitialized) {
            this.session = session
            ring = OrderedRing(wire.inboundWindow, session.laneWake)
        }
        verdict = Verdict.Unset
        this.link = Link.Final
        goodbye = Goodbye.NotSaid
        leaving = Leaving.No
        return MqttMachine(this)
    }

    override fun verdict(end: Failure): Failure =
        when (val v = verdict) {
            is Verdict.Set -> v.end
            is Verdict.Unset -> fromLink(end)
        }

    private fun fromLink(end: Failure): Failure =
        when (end) {
            // Below MQTT (a TLS alert, a WebSocket close, a FIN without DISCONNECT): to MQTT, the link was lost.
            is End.ByPeer, is End.Violated -> End.Lost(LossKind.Other)
            else -> end
        }

    /** The machine's own account of how its link ended; the first one stands. Lane only. */
    internal fun record(end: Failure) {
        if (verdict is Verdict.Unset) verdict = Verdict.Set(end)
    }

    /** The end the machine saw: its own record, else the link's [end] as it came. */
    internal fun seen(end: Failure): Failure =
        when (val v = verdict) {
            is Verdict.Set -> v.end
            is Verdict.Unset -> end
        }

    // ── operations (lane) ───────────────────────────────────────────────────────────────────────────────────────────

    /**
     * [op] ran: it waits for its first write. Answers false when it was settled at once instead: a QoS 0 PUBLISH is never queued,
     * so one the lane takes in while no link is Live (it was placed while a link was, and the link went before the lane saw it)
     * is settled [MqttOutcome.NOT_SENT_OFFLINE]. A call settled here is not [MqttOp.ran].
     */
    internal fun ran(op: MqttOp): Boolean {
        op.ranAt = stamp()
        byId[op.packetId] = op
        used.add(op.packetId)
        if (op is PublishOp && op.qos == QoS.AtMostOnce && !online()) {
            finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_OFFLINE, 0))
            return false
        }
        if (op is PublishOp) lookAgainAt(expiryOf(op))
        when (op.turn) {
            Turn.InOrder -> queue[(queueHead + queued) % queue.size] = op
            Turn.First -> {
                queueHead = (queueHead + queue.size - 1) % queue.size
                queue[queueHead] = op
            }
        }
        queued++
        return true
    }

    /**
     * The link ended: a QoS 0 PUBLISH still queued (the lane took it in while a link was Live, and it waits behind a QoS 1/2 the quota
     * or the room holds back) is settled [MqttOutcome.NOT_SENT_OFFLINE], as one taken in offline is: QoS 0 is never kept through an
     * outage. The rest of the queue keeps its order. Lane only.
     */
    internal fun dropQueuedAtMostOnce() =
        keepQueued { op ->
            if (op !is PublishOp || op.qos != QoS.AtMostOnce) return@keepQueued true
            finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_OFFLINE, 0))
            false
        }

    // ── messages that wait, link or no link (lane) ──────────────────────────────────────────────────────────────────

    // Set by a caller that took back a message, or left a SUBSCRIBE, the lane may have taken in; read at the end of every pass.
    private val takenBack = AtomicInt(0)

    // The earliest expiry among the messages this looks after; Long.MAX_VALUE when none has one.
    private var lookAt = Long.MAX_VALUE

    /** Any thread: something in the lane's queue may not be wanted any more; the caller wakes the lane next. */
    internal fun lookAgain() = takenBack.store(1)

    private fun lookAgainAt(time: Long) {
        if (time < lookAt) lookAt = time
    }

    /** When [op]'s Message Expiry Interval is over (§3.3.2.3.3), counted from when it was placed; [Long.MAX_VALUE] for one that has none. */
    private fun expiryOf(op: PublishOp): Long =
        op.body.lifetime.fold({ Long.MAX_VALUE }, { seconds ->
            val end = op.placedAt + seconds * NANOS_PER_SECOND
            if (end < op.placedAt) Long.MAX_VALUE else end
        })

    private fun isExpired(
        op: PublishOp,
        now: Nanos,
    ): Boolean = expiryOf(op).let { it != Long.MAX_VALUE && now.raw >= it && now.raw > op.placedAt }

    /** What is left of [op]'s lifetime at [now], for its next write: whole seconds, rounded up, 0 when it is over. */
    internal fun tellRemaining(
        op: PublishOp,
        now: Nanos,
    ) {
        val end = expiryOf(op)
        if (end != Long.MAX_VALUE) op.body.remaining(((end - now.raw).coerceAtLeast(0) + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND)
    }

    /**
     * Before [op]'s first write: whether it is the session's to write. A message its caller took back is settled
     * [MqttOutcome.NOT_SENT_TAKEN_BACK], one that waited past its lifetime [MqttOutcome.NOT_SENT_EXPIRED].
     */
    internal fun claimed(
        op: PublishOp,
        now: Nanos,
    ): Boolean {
        val outcome =
            when {
                !op.claimForWrite() -> MqttOutcome.NOT_SENT_TAKEN_BACK
                isExpired(op, now) -> MqttOutcome.NOT_SENT_EXPIRED
                else -> return true
            }
        finish(op, MqttOutcome.of(outcome, 0))
        return false
    }

    /** [op], which no link has run, in an offline pass: settled, or when to ask again. */
    internal fun offline(
        op: PublishOp,
        now: Nanos,
    ): Due {
        when {
            op.qos == QoS.AtMostOnce -> finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_OFFLINE, 0))
            op.isTakenBack() || isExpired(op, now) -> {
                val _ = claimed(op, now)
            }
            else -> return dueAt(expiryOf(op), now)
        }
        return Due.Never
    }

    private fun dueAt(
        time: Long,
        now: Nanos,
    ): Due = if (time == Long.MAX_VALUE) Due.Never else Due.at(Nanos(maxOf(time, now.raw + 1)))

    /** The link ended: from now on the messages written on it are looked after here too. */
    internal fun unlinked() {
        lookAt = 0
    }

    /**
     * What the session asks at the end of every pass, link or no link: nothing is kept beyond the process, but this is where the messages a
     * link took in are looked after. One that waits for its first write is settled when it was taken back or its lifetime is over; one that
     * was written and not acknowledged, with no link up, is told that its lifetime is over and stays owed ([MQTT-4.4.0-1]).
     */
    override val store: SessionStore =
        object : SessionStore {
            override fun endOfPass(now: Nanos): Due {
                inbound.passEnded()
                if (takenBack.load() != 0 || now.raw >= lookAt) {
                    takenBack.store(0)
                    lookAt = Long.MAX_VALUE
                    lookAfterQueued(now)
                    if (!online()) lookAfterWritten(now)
                }
                return dueAt(lookAt, now)
            }
        }

    private fun lookAfterQueued(now: Nanos) =
        keepQueued { op ->
            if (op is ListOp && !op.sent && events.load().isUnread(op)) {
                finish(op, MqttOutcome.of(MqttOutcome.WITHDRAWN, 0))
                return@keepQueued false
            }
            if (op !is PublishOp || op.stage != PublishOp.Stage.Queued) return@keepQueued true
            if ((op.isTakenBack() || isExpired(op, now)) && !claimed(op, now)) return@keepQueued false
            lookAgainAt(expiryOf(op))
            true
        }

    private fun lookAfterWritten(now: Nanos) {
        for (op in byId) {
            if (op !is PublishOp || op.stage != PublishOp.Stage.Sent || op.expiry == PublishOp.Expiry.Told) continue
            if (isExpired(op, now)) {
                op.expiry = PublishOp.Expiry.Told
                val _ = session.reach(op.seq, MqttOutcome.of(MqttOutcome.EXPIRED_AFTER_WRITE, 0).outcome())
            } else {
                lookAgainAt(expiryOf(op))
            }
        }
    }

    /** Drops from the queue each operation [keep] settled (it answers false); the rest keep their order. */
    private inline fun keepQueued(keep: (MqttOp) -> Boolean) {
        var kept = 0
        val count = queued
        for (i in 0 until count) {
            val at = (queueHead + i) % queue.size
            val op = queue[at]!!
            queue[at] = null
            if (keep(op)) {
                queue[(queueHead + kept) % queue.size] = op
                kept++
            }
        }
        queued = kept
    }

    /** The op holding [id], or null for a free identifier or one past the table (a peer may name any 16-bit value). */
    internal fun opFor(id: Int): MqttOp? = if (id < byId.size) byId[id] else null

    internal fun peekQueued(): MqttOp = queue[queueHead]!!

    internal fun dequeue() {
        queue[queueHead] = null
        queueHead = (queueHead + 1) % queue.size
        queued--
    }

    internal fun stamp(): Long = ++stamps

    /** How many links reached a machine of this session. */
    internal var links = 0
        private set

    /** The number of the next link's machine: 1, 2, … so a link tells its own quota's holders from an earlier link's. */
    internal fun nextLink(): Int = ++links

    /** Frees [op]'s identifier and settles its place with [outcome]. */
    internal fun finish(
        op: MqttOp,
        outcome: MqttOutcome,
    ) {
        if (outcome.kind == MqttOutcome.NOT_SENT_TAKEN_BACK) events.load().takenBack(op)
        if (byId[op.packetId] === op) byId[op.packetId] = null
        session.settle(op.seq, outcome.outcome())
    }

    private sealed interface Verdict {
        object Unset : Verdict

        class Set(
            val end: Failure,
        ) : Verdict
    }

    companion object {
        private val NO_ORPHANS = arrayOf<Orphan>()
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** Packet identifiers are 1 to 65535; the table's size is a power of two at least the bound. */
        const val MAX_IN_FLIGHT: Int = 1 shl 15
    }
}
