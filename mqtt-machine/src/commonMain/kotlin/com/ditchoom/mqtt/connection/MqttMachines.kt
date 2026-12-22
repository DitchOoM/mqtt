@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.PeerRules
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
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
     * after [MqttMachines.settle] and every earlier place's, in arrival order. [Reception.Waits] only for a session with a store: then
     * [kept] stays the caller's, who offers it again when [readersChanged].
     */
    fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        from: From,
    ): Reception

    /** Whether something that waits may be taken now: a subscription came, began to read, or has room again. */
    fun readersChanged(): Boolean = false

    /** What waits is offered again from here on, oldest first. */
    fun handingOver() = Unit

    /** [kept] goes on waiting: what comes after it for the same readers does too. True when it has readers. */
    fun holdBack(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = true

    /** Whether somebody reads the topic of [kept] now. */
    fun isRead(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = true

    /** A CONNACK accepted the link; [resumed] when the server kept the session (Session Present). */
    fun connected(resumed: Boolean)

    /** The link ended: places not yet retired are dropped (their messages are redelivered on a resumed session). */
    fun linkEnded()

    /** [op], a message an earlier process left in the store, ended as [outcome]. Its bytes are given back already. */
    fun restoredEnded(
        op: RestoredPublish,
        outcome: MqttOutcome,
    ) = Unit

    /** A message an earlier process left in the store is over, and its place is free. */
    fun restoredIsOver() = Unit

    /** As [restoredIsOver], of one that was given up before a link ran it: its place is free when this pass has ended. */
    fun restoredIsGivenUp() = Unit

    /** A pass of the lane is over, on a link or without one. */
    fun passEnded() = Unit
}

/** Where a message that is handed over comes from. */
internal enum class From {
    /** The link, just now. */
    Link,

    /** It waited for a reader. */
    Waiting,
}

/** Whether a received message has a handler. */
internal enum class Reception {
    Taken,

    /** Taken by a handler that ends with this process, as whoever asked the question does: never stored, however slow it is. */
    TakenForNow,

    /** Its reader has not come, or has no room, or something before it waits. */
    Waits,
}

/** More in-flight operations than distinct packet identifiers can name. */
internal class InFlightOverIds(
    val asked: Int,
) : IllegalArgumentException() {
    override val message: String get() = "at most ${MqttMachines.MAX_IN_FLIGHT} operations in flight, not $asked"
}

/** The store holds [asked] unfinished messages of ours under identifiers that [allowed] operations in flight do not reach. */
internal class StoredOverLimit(
    val asked: Int,
    val allowed: Int,
) : IllegalArgumentException() {
    override val message: String get() = "$asked stored messages need their packet identifiers, and the limits allow $allowed in flight"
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
    /** What the session keeps beyond the process. */
    records: Records = Records.None,
) : MachineFactory {
    /** The send queue's capacity: a power of two holding every place the session can have. */
    private val places: Int = 1 shl (Int.SIZE_BITS - (limits.maxInFlightOps - 1).countLeadingZeroBits())

    init {
        if (limits.maxInFlightOps > MAX_IN_FLIGHT) throw InFlightOverIds(limits.maxInFlightOps)
    }

    /** The order between the store and the link, or that there is no store. */
    internal val keeping: Keeping =
        when (records) {
            Records.None -> Keeping.Nothing
            is Records.In -> Keeping.InStore(Ledger(this, records))
        }

    internal val keepsMessages: Boolean get() = keeping is Keeping.InStore

    /** The messages of ours among them, oldest first. Filled before anything runs. */
    internal val restored = ArrayList<RestoredPublish>()

    /** What an earlier process left in the store. */
    internal val stored: StoredSession = if (records is Records.In) records.stored else StoredSession.Empty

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

    // 1 from the moment a link's machine is made until that link ends; 0 while a dial has not produced a link. Any thread.
    private val linkOpen = AtomicInt(0)

    /** Whether a link exists (a dial answered and its machine runs), Live or not yet. False while a dial is pending or the plan waits. Any thread. */
    internal fun hasLink(): Boolean = linkOpen.load() == 1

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
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.begin()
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
        val keeping = keeping
        if (keeping !is Keeping.InStore) {
            val settled = ring.settle(seq, how)
            return if (settled == Settle.Superseded) settleOrphan(seq.raw, how) else settled
        }
        // Numbers below 0 are messages the store gave back: no ring gave them.
        if (seq.raw >= 0) {
            keeping.ledger.received.finishing(seq.raw)
            val settled = ring.settle(seq, how)
            if (settled == Settle.Settled) return settled
        }
        val stored = keeping.ledger.received.stored(seq.raw)
        val settled = if (stored != null) stored.settle(how) { Settle.Superseded } else settleOrphan(seq.raw, how)
        // The store is told by the lane.
        session.laneWake.wake()
        return settled
    }

    /**
     * Whether a message whose link ended before its handler began is handed over again when the server sends it again: a QoS 1 one is. A
     * second copy of a QoS 2 message is answered from the record ([Orphan]), and of one in the store there is none: the first copy is the
     * one to handle. Any thread.
     */
    fun comesAgain(
        seq: Seq,
        message: InboundView,
    ): Boolean {
        if (seq.raw < 0 || (message.flags ushr 1) and 3 == QoS.ExactlyOnce.level) return false
        val keeping = keeping
        return keeping !is Keeping.InStore || keeping.ledger.received.stored(seq.raw) == null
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

    /** Lane: what unretired place [seq] is of: the message's identifier, then its QoS from bit 16. */
    internal fun placeOf(seq: Long): Int = placed[(seq % placed.size).toInt()]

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
        val keeping = keeping
        ring.reset { payload, was ->
            val id = (payload and 0xFFFF).toInt()
            if (was != Unretired.Open) forgetOrphan(id)
            val qos = ((payload ushr 16) and 3).toInt()
            val unhanded = keeping is Keeping.InStore && keeping.ledger.received.isUnhanded(headSeq)
            headSeq++
            if (unhanded && was == Unretired.Open) handled[id] = HandledRecord.NONE else each(id, qos, was)
            if (keeping is Keeping.InStore) keeping.ledger.received.dropped(id, qos, was)
        }
    }

    /** Lane: gives every unretired QoS 2 place an open [Orphan]: the one it was reserved for, or a new one. */
    internal fun ownPlaces() {
        val before = orphans
        val made = ArrayList<Orphan>()
        val keeping = keeping
        for (seq in headSeq until nextSeq) {
            val payload = placeOf(seq)
            if ((payload ushr 16) and 3 != QoS.ExactlyOnce.level) continue
            if (keeping is Keeping.InStore && keeping.ledger.received.isUnhanded(seq)) continue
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

    /** The session these machines are for, before it runs: an offline pass comes before the first link's machine. */
    internal fun serve(session: Session) {
        this.session = session
        val keeping = keeping
        if (keeping !is Keeping.InStore) return
        keeping.ledger.attach(session)
        if (!stored.exists) return
        // The session of the earlier process is this client's own: it is asked for as on any later link, and the server may say it is present.
        accepted = Accepted.Once
        atBroker = AtBroker.MayHold
        connectStart = wire.laterStart
        keeping.ledger.restore(stored)
        restore(session, stored.outbound, keeping.ledger)
    }

    /**
     * Gives each message of ours the packet identifier it had: the session's slots come in order as long as nobody else reserves, so
     * every slot is taken once and the ones nobody needs are given back at once.
     */
    private fun restore(
        session: Session,
        outbound: List<StoredSession.Message>,
        ledger: Ledger,
    ) {
        val waiting = HashMap<Int, RestoredOp>()
        for (identifier in stored.sent) {
            val op = RestoredIdentifier(this)
            op.entry = identifier.entry
            op.recording = Recording.Stored
            op.sentAt = stamp()
            waiting[identifier.id] = op
        }
        for (message in outbound) {
            val delivery = delivery(message.packet)
            val op = RestoredPublish(this, wire.stored(message.packet), delivery.qos, ledger.age(message))
            op.entry = message.entry
            op.key = message.key
            op.recording = Recording.Stored
            if (message.progress == StoredSession.Progress.NeverSent) {
                op.leaves = Leaves.Later
            } else {
                // It may have left: nobody can take it back any more.
                val _ = op.claimForWrite()
                op.stage = if (message.progress == StoredSession.Progress.ServerHasIt) PublishOp.Stage.Released else PublishOp.Stage.Sent
            }
            restored += op
            op.sentAt = stamp()
            waiting[delivery.fold({ 0 }, { id, _ -> id.value })] = op
        }
        val asked = waiting.size
        repeat(session.slots) { slot ->
            val op: Op = waiting.remove(slot + 1) ?: Unneeded
            session.reserve(op, {
                throw StoredOverLimit(asked, limits.maxInFlightOps)
            }, { throw StoredOverLimit(asked, limits.maxInFlightOps) }) { seq ->
                if (op is RestoredOp) {
                    op.placed(session, seq)
                    session.submit(seq)
                } else {
                    val _ = session.abandon(seq)
                }
            }
        }
        if (waiting.isNotEmpty()) throw StoredOverLimit(asked, limits.maxInFlightOps)
    }

    private object Unneeded : Op() {
        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    /** The delivery of the whole PUBLISH at [packet]'s position. */
    internal fun delivery(packet: ReadBuffer): Delivery {
        wire.peek(packet, Int.MAX_VALUE)
        return wire.publishDelivery(packet)
    }

    private val carried = CarriedIds(CarriedIds.MAX)

    private fun read(kept: ByteSegments): CarriedIds {
        val packet = kept.onlyRun()
        wire.peek(packet, Int.MAX_VALUE)
        carried.count = wire.subscriptionIds(packet, wire.inbound(packet), carried.values)
        return carried
    }

    /** A message that waited is offered to its handler, holding place [seq]. */
    internal fun handOver(
        seq: Seq,
        kept: ByteSegments,
    ): Reception = inbound.ordered(seq, kept, InboundTopic.InFrame, read(kept), From.Waiting)

    /** A message goes on waiting. */
    internal fun holdBack(kept: ByteSegments): Boolean = inbound.holdBack(kept, read(kept))

    /** The topic [kept] was published to, copied. */
    internal fun topicOf(kept: ByteSegments): TopicName = topicOf(kept.onlyRun())

    /** The topic of the whole PUBLISH at [packet]'s position, copied. */
    @OptIn(MqttCodecInternals::class)
    internal fun topicOf(packet: ReadBuffer): TopicName {
        wire.peek(packet, Int.MAX_VALUE)
        val view = wire.inbound(packet)
        return LentTopicName.open(packet, packet.position() + view.topicOffset, view.topicLength).owned()
    }

    /** How many places are not retired yet. Lane only. */
    internal fun unretired(): Int = (nextSeq - headSeq).toInt()

    internal fun orphans(): Array<Orphan> = orphans

    /** The server kept nothing of the session: neither the record of what was handled, nor the handlers that still run. Lane only. */
    internal fun serverForgot() {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.received.serverForgot()
        handled.clear()
        forgetOrphans()
    }

    /** Why a message is not sent though the store has it: the store stopped, or the session ended. */
    private var stillStoredFor: Failure = End.WeFinished

    internal fun whyStillStored(): Failure {
        val keeping = keeping
        return if (keeping is Keeping.InStore && keeping.ledger.isStopped) keeping.ledger.whyStopped().failure() else stillStoredFor
    }

    /** The session is over with [last]: nothing is told on its lane any more. */
    internal fun sessionOver(last: Failure) {
        stillStoredFor = last
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.sessionOver()
    }

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine {
        if (!::ring.isInitialized) {
            if (!::session.isInitialized) serve(session)
            ring = OrderedRing(wire.inboundWindow, session.laneWake)
        }
        linkOpen.store(1)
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

    /** The link's machine has ended. Lane only. */
    internal fun linkEnded() = linkOpen.store(0)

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
        // It waits for the CONNACK, which says whether the server knows the session it was sent in.
        if (op is RestoredOp && op.stage != PublishOp.Stage.Queued) return true
        if (op is PublishOp && op.qos == QoS.AtMostOnce && !online()) {
            finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_OFFLINE, 0))
            return false
        }
        if (op is PublishOp && !isKept(op)) return false
        if (op is ListOp && !isKept(op)) return false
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

    /** The store answered for [op]'s record, in the lane's next pass: now it may be written, or it never is. Lane only. */
    internal fun recorded(
        op: MqttOp,
        how: Settlement,
    ) {
        val keeping = keeping
        if (op.recording !== Recording.Pending || keeping !is Keeping.InStore) return
        if (how == Settlement.Done) {
            if (op is PublishOp && op.keeps == PublishOp.Keeps.Message) op.packetClosed()
            op.recording = Recording.Stored
            return
        }
        op.recording = Recording.Refused(keeping.ledger.whyStopped())
        // The store stopped after it took the record: the message is not sent now, and may be found again.
        val mayComeBack = op is PublishOp && op.isInStore
        op.entry = Records.In.NO_ENTRY
        if (op is PublishOp) {
            val _ = op.claimForWrite()
        }
        keepQueued { it !== op }
        finish(op, if (mayComeBack) Ledger.STILL_STORED else NOT_STORED)
    }

    /** As the other: a SUBSCRIBE whose subscription the store did not take is finished. Lane only. */
    private fun isKept(op: ListOp): Boolean {
        val keeping = keeping
        val files = op.files
        if (keeping !is Keeping.InStore || files !is Files.Subscription) return true
        keeping.ledger.subscribing(op, files)
        if (op.recording !is Recording.Refused) return true
        finish(op, NOT_STORED)
        return false
    }

    /** The server granted the filter [key]. Lane only. */
    internal fun subscribed(key: String) {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.subscribed(key)
    }

    /** The filter [key] is held as it was before the last SUBSCRIBE for it, or not at all. Lane only. */
    internal fun notSubscribed(key: String) {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.notSubscribed(key)
    }

    /** The server holds nothing of the filter [key] any more. Lane only. */
    internal fun unsubscribed(key: String) {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.unsubscribed(key)
    }

    /** Whether [op] goes on: it has its record in the store, or needs none. One the store did not take is finished. Lane only. */
    private fun isKept(op: PublishOp): Boolean {
        val keeping = keeping
        if (keeping !is Keeping.InStore || op.qos == QoS.AtMostOnce || op.recording !== Recording.None) return true
        // The server holds no QoS 1 identifier beyond the acknowledgement: there is nothing to remember.
        if (op.keeps == PublishOp.Keeps.Identifier && op.qos == QoS.AtLeastOnce) return true
        keeping.ledger.publish(op)
        if (op.recording !is Recording.Refused) return true
        finish(op, MqttOutcome.of(if (op.claimForWrite()) MqttOutcome.NOT_STORED else MqttOutcome.NOT_SENT_TAKEN_BACK, 0))
        return false
    }

    /** [op] was never written and will not be: [outcome], once the store cannot bring it back. Lane only. */
    internal fun unsent(
        op: PublishOp,
        outcome: MqttOutcome,
    ) {
        val keeping = keeping
        if (op.isInStore && keeping is Keeping.InStore) keeping.ledger.leave(op, outcome) else finish(op, outcome)
    }

    /** [op], which no link ran, was given up. Lane only, while its place is still its own. */
    internal fun cancelled(op: PublishOp) {
        val outcome = MqttOutcome.of(op.givenUpAs, 0)
        val keeping = keeping
        if (op.isInStore && keeping is Keeping.InStore) keeping.ledger.leave(op, outcome) else op.left(outcome)
    }

    /** [op], never written, ended as [outcome]. It may hold its place no longer: it was given up in the queue, or the session is over. Lane only. */
    internal fun left(
        op: PublishOp,
        outcome: MqttOutcome,
    ) {
        if (byId[op.packetId] === op) byId[op.packetId] = null
        if (session.settle(op.seq, outcome.outcome()) != Settle.Settled) op.left(outcome)
    }

    /**
     * The server started a fresh session: [restored], messages of an earlier process that nobody waits for, go out as new ones before
     * everything that waits, in the order they had. Also one the server had said it has (PUBREC): it may have dropped it with the
     * session. So each may arrive twice, and none is lost; the observer is told once. Lane only.
     */
    internal fun sendAnew(restored: List<RestoredPublish>) {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.lostSession(restored)
        for (op in restored.asReversed()) {
            op.stage = PublishOp.Stage.Queued
            queueHead = (queueHead + queue.size - 1) % queue.size
            queue[queueHead] = op
            queued++
        }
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
        unsent(op, MqttOutcome.of(outcome, 0))
        return false
    }

    /** [op], which no link has run, in an offline pass: settled, or when to ask again. */
    internal fun offline(
        op: PublishOp,
        now: Nanos,
    ): Due {
        when {
            op.qos == QoS.AtMostOnce -> finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_OFFLINE, 0))
            op is RestoredOp && op.stage != PublishOp.Stage.Queued -> Unit
            op.isTakenBack() || isExpired(op, now) -> {
                if (op.isInStore) {
                    // Its place is free at once, and its caller is told when the store has let go of it ([cancelled]).
                    op.givenUpAs = if (op.claimForWrite()) MqttOutcome.NOT_SENT_EXPIRED else MqttOutcome.NOT_SENT_TAKEN_BACK
                    val _ = session.cancelQueued(op.seq)
                } else {
                    val _ = claimed(op, now)
                }
            }
            isKept(op) -> return dueAt(expiryOf(op), now)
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
                val keeping = keeping
                if (keeping is Keeping.InStore) {
                    if (!hasLink()) keeping.ledger.pass(StoreAnswers.NoLink)
                    // Last: everything this pass has for the store is in one commit.
                    keeping.ledger.endOfPass()
                }
                return dueAt(lookAt, now)
            }
        }

    private fun lookAfterQueued(now: Nanos) =
        keepQueued { op ->
            if (op is ListOp && !op.sent && op.standing(SessionAtBroker.Kept) === Standing.Unwanted) {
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

    /** The PUBLISHes that wait for their first write, in order. */
    internal fun queuedPublishes(): List<PublishOp> {
        val out = ArrayList<PublishOp>(queued)
        for (i in 0 until queued) {
            val op = queue[(queueHead + i) % queue.size]
            if (op is PublishOp && op.stage == PublishOp.Stage.Queued) out += op
        }
        return out
    }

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
        if (byId[op.packetId] === op) byId[op.packetId] = null
        val keeping = keeping
        if (op is PublishOp && keeping is Keeping.InStore) keeping.ledger.over(op)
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
        private val NOT_STORED = MqttOutcome.of(MqttOutcome.NOT_STORED, 0)

        /** Packet identifiers are 1 to 65535; the table's size is a power of two at least the bound. */
        const val MAX_IN_FLIGHT: Int = 1 shl 15
    }
}
