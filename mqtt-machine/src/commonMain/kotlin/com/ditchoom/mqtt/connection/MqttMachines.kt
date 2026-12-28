@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketType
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

/** More in-flight operations than distinct packet identifiers can name. */
internal class InFlightOverIds(
    val asked: Int,
) : IllegalArgumentException() {
    override val message: String get() = "at most ${MqttMachines.MAX_IN_FLIGHT} operations in flight, not $asked"
}

/** What the store gave for a message of ours or the peer's is no whole QoS 1 or 2 PUBLISH, and nothing else. */
internal class StoredNoPublish(
    val bytes: Int,
) : IllegalArgumentException() {
    override val message: String get() = "$bytes bytes that are no QoS 1 or 2 PUBLISH"
}

/** What the store holds of our unfinished messages needs [needed] operations in flight, for their number or their packet identifiers; the limits allow [allowed]. */
internal class StoredOverLimit(
    val needed: Int,
    val allowed: Int,
) : IllegalArgumentException() {
    override val message: String get() = "stored messages need $needed operations in flight, and the limits allow $allowed"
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
    /** How many of the operations in flight the session's owner keeps for its own. */
    private val ownPlaces: Int = 0,
) : MachineFactory {
    init {
        if (limits.maxInFlightOps > MAX_IN_FLIGHT) throw InFlightOverIds(limits.maxInFlightOps)
    }

    /** The order between the store and the link, or that there is no store. */
    internal val keeping: Keeping =
        when (records) {
            Records.None -> Keeping.Nothing
            is Records.In -> Keeping.InStore(Ledger(this, records))
        }

    /** The places of what the server sends. */
    internal val places = Places(this)

    /** The handlers at work on received messages: a session without a store does not count them. */
    internal val handlers =
        Handlers {
            session.laneWake.wake()
            inbound.handlersQuiet()
        }

    /** What this side sends. */
    internal val sends = SendQueue(this)

    /** What the broker may hold of this client. */
    internal val atServer = SessionAtServer(this)

    /** The app that ends its session for good. */
    internal val ending = SessionEnding(this)

    internal val keepsMessages: Boolean get() = keeping is Keeping.InStore

    /** The messages of ours among them, oldest first. Filled before anything runs. */
    internal val restored = ArrayList<RestoredPublish>()

    /** What an earlier process left in the store. */
    internal val stored: StoredSession = if (records is Records.In) records.stored else StoredSession.Empty

    // ── outbound, across links (lane) ───────────────────────────────────────────────────────────────────────────────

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
        atServer.goodbye = SessionAtServer.Goodbye.Said
    }

    /** The dial that ended with [end] made no link that reached a machine of ours: [end] is why, not how an earlier link of the connect ended. */
    internal fun notReached(end: Failure) {
        verdict = Verdict.Set(fromLink(end))
        atServer.goodbye = SessionAtServer.Goodbye.NotSaid
        this.link = Link.Final
    }

    // ── how the last link ended, as the machine saw it (lane) ───────────────────────────────────────────────────────
    private var verdict: Verdict = Verdict.Unset
    internal lateinit var session: Session
        private set

    // ── MachineFactory ──────────────────────────────────────────────────────────────────────────────────────────────

    /** The session these machines are for, before it runs: an offline pass comes before the first link's machine. */
    internal fun serve(session: Session) {
        this.session = session
        val keeping = keeping
        if (keeping !is Keeping.InStore) return
        keeping.ledger.attach(session)
        if (!stored.exists) return
        // The session of the earlier process is this client's own: it is asked for as on any later link, and the server may say it is present.
        atServer.resumesAnEarlierRun()
        keeping.ledger.heldBy(::letGo)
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
            op.sentAt = sends.stamp()
            waiting[identifier.id] = op
        }
        for (message in outbound) {
            val delivery = storedDelivery(message.packet)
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
            message.taken()
            op.sentAt = sends.stamp()
            waiting[delivery.fold({ 0 }, { id, _ -> id.value })] = op
        }
        // An identifier is a slot's number: as many operations in flight as the highest one has such a slot.
        val highest = waiting.keys.maxOrNull() ?: 0
        val needed = maxOf(waiting.size + ownPlaces, if (highest > session.slots) highest else 0)
        if (needed > limits.maxInFlightOps) throw StoredOverLimit(needed, limits.maxInFlightOps)
        repeat(session.slots) { slot ->
            val op: Op = waiting.remove(slot + 1) ?: Unneeded
            session.reserve(op, {
                throw StoredOverLimit(needed, limits.maxInFlightOps)
            }, { throw StoredOverLimit(needed, limits.maxInFlightOps) }) { seq ->
                if (op is RestoredOp) {
                    op.placed(session, seq)
                    session.submit(seq)
                } else {
                    val _ = session.abandon(seq)
                }
            }
        }
    }

    /** No client came of these machines: what they took over of the stored session is given back. */
    private fun letGo() {
        for (op in restored) op.letGo()
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.received.letGo()
    }

    private object Unneeded : Op() {
        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    /**
     * The delivery of a stored PUBLISH, which is all of [packet].
     *
     * @throws StoredNoPublish when it is not that.
     * @throws com.ditchoom.mqtt.MqttDecodeException when its bytes are no MQTT.
     */
    internal fun storedDelivery(packet: ReadBuffer): Delivery {
        val size = packet.remaining()
        val isWhole = wire.peek(packet, Int.MAX_VALUE).fold({ type, total -> type == PacketType.Publish && total == size }, { false })
        if (!isWhole) throw StoredNoPublish(size)
        return wire.publishDelivery(packet).also { if (it.qos == QoS.AtMostOnce) throw StoredNoPublish(size) }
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

    /** The readers the message [kept] waits for. */
    internal fun readersOf(kept: ByteSegments): Readers = inbound.readersOf(kept, read(kept))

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

    /** The session's owner is ready to be asked: what an earlier process left is counted, and of it what [which] names is deleted. */
    internal fun opened(which: (Unread) -> Boolean) {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.opened(which)
    }

    /** The session is over, and handlers that outlived its lane may be done since: that is stored, so that no later run repeats them. Nobody else uses the lane any more. */
    internal fun handledAfterTheEnd() {
        val keeping = keeping
        if (keeping is Keeping.InStore) keeping.ledger.handledAfterTheEnd()
    }

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine {
        if (!places.isOpen) {
            if (!::session.isInitialized) serve(session)
            places.ring = OrderedRing(wire.inboundWindow, session.laneWake)
        }
        linkOpen.store(1)
        verdict = Verdict.Unset
        this.link = Link.Final
        atServer.goodbye = SessionAtServer.Goodbye.NotSaid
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

    override val store: SessionStore get() = sends.store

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

    /** How many links reached a machine of this session. */
    internal var links = 0
        private set

    /** The number of the next link's machine: 1, 2, … so a link tells its own quota's holders from an earlier link's. */
    internal fun nextLink(): Int = ++links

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
