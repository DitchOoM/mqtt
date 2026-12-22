@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import kotlin.concurrent.Volatile

/** What became of a QoS 1/2 PUBLISH that was just read. */
internal enum class Admitted {
    /** It is dealt with: kept, answered from the record, or dropped because the store stopped. */
    Yes,

    /** The window is full. */
    PastWindow,

    /** The store is full: it waits. */
    NoRoom,
}

/** What a link does once the store answered; between links, nothing. */
internal interface StoreAnswers {
    fun acknowledge(then: Then)

    fun complete(id: Int)

    fun release(id: Int)

    object NoLink : StoreAnswers {
        override fun acknowledge(then: Then) = Unit

        override fun complete(id: Int) = Unit

        override fun release(id: Int) = Unit
    }
}

/**
 * The order between the store and the link, for a session that keeps its messages in [records]. Nothing is told to the server
 * before the store has it: a PUBLISH of ours leaves after its record, PUBREL after "the server has it", a received message is
 * handed over after its record and acknowledged after "handled", PUBCOMP leaves after "over". Lane only.
 */
internal class Ledger(
    private val m: MqttMachines<*>,
    private val records: Records.In,
) {
    private val window = m.wire.inboundWindow

    // The entry of each identifier the server may name, until it lets go of it.
    private val entryOf = EntriesById()

    // Received messages whose record the store has not answered yet, in arrival order: they are not handed over before.
    private val arrivals = LongArray(window)
    private val arrived = IntArray(window)
    private var arrivalsHead = 0
    private var arrivalsCount = 0

    // Retired places whose "handled" is not stored, or whose acknowledgement is not written.
    private var unanswered = 0

    // PUBRELs read, and PUBRECs read, whose note is not appended yet.
    private val toComplete = IdSet()
    private val toRelease = IdQueue()

    // Handlers of messages the server does not hold for us any more: their entries are over when they are done.
    @Volatile private var leftovers: List<Orphan> = emptyList()

    // Messages given up before they were written, by entry, until "over" is stored.
    private val leaving = LinkedHashMap<Long, PublishOp>()

    private var restored: List<StoredSession.Message> = emptyList()

    /** The entries of one filter: the one the server holds, and the one a SUBSCRIBE that is not answered asks for; 0 for none. */
    private class Filed(
        var held: Long,
        var asked: Long,
    )

    private val subscriptions = HashMap<String, Filed>()

    fun attach(session: Session) = records.attach(session, 4 * window + 2 * m.byId.size)

    val isStopped: Boolean get() = records.isStopped

    fun age(message: StoredSession.Message) = records.age(message.at)

    fun whyStopped() = records.whyStopped()

    fun endOfPass() = records.endOfPass()

    // ── our messages ────────────────────────────────────────────────────────────────────────────────────────────────

    fun publish(op: PublishOp) {
        op.recording = records.store(op, EntryKind.OutboundPublish, op.packet(m.memory))
    }

    // ── the session and its subscriptions ───────────────────────────────────────────────────────────────────────────

    /** Whether the session's own record is stored. */
    private enum class Beginning { NotStored, Stored }

    private var beginning = Beginning.NotStored

    /** A server accepted the session. One the store had no room for is stored when the next link is accepted: what is stored behind it says as much. */
    fun begin() {
        if (beginning == Beginning.Stored || !records.begin(SessionRecord.encode(m.wire.version, m.memory))) return
        beginning = Beginning.Stored
    }

    /** Knows again what an earlier process left of the session itself. */
    fun restore(session: StoredSession) {
        if (session.beginning is StoredSession.Beginning.Accepted) beginning = Beginning.Stored
        for (s in session.subscriptions) subscriptions[s.what.filter.toString()] = Filed(s.entry, Records.In.NO_ENTRY)
        restore(session.inbound)
    }

    /** [op] asks for a subscription: it is stored before it is written. What the server held of the filter stays stored until it answered. */
    fun subscribing(
        op: ListOp,
        what: Files.Subscription,
    ) {
        op.recording = records.store(op, EntryKind.Subscription, what.subscription.encode(m.memory))
        if (op.entry == Records.In.NO_ENTRY) return
        val filed = subscriptions.getOrPut(what.key) { Filed(Records.In.NO_ENTRY, Records.In.NO_ENTRY) }
        records.note(filed.asked, EntryNote.Over)
        filed.asked = op.entry
    }

    /** The server granted the filter [key] as it was asked for last. */
    fun subscribed(key: String) {
        val filed = subscriptions[key] ?: return
        if (filed.asked == Records.In.NO_ENTRY) return
        records.note(filed.held, EntryNote.Over)
        filed.held = filed.asked
        filed.asked = Records.In.NO_ENTRY
    }

    /** What was asked for last of the filter [key] will not be: it is held as it was before, or not at all. */
    fun notSubscribed(key: String) {
        val filed = subscriptions[key] ?: return
        records.note(filed.asked, EntryNote.Over)
        filed.asked = Records.In.NO_ENTRY
        if (filed.held == Records.In.NO_ENTRY) subscriptions.remove(key)
    }

    /** The server holds nothing of the filter [key] any more. */
    fun unsubscribed(key: String) {
        val filed = subscriptions.remove(key) ?: return
        records.note(filed.asked, EntryNote.Over)
        records.note(filed.held, EntryNote.Over)
    }

    // ── our messages, once stored ───────────────────────────────────────────────────────────────────────────────────

    /** The server has [op]'s message: PUBREL leaves once that is stored. */
    fun serverHas(op: PublishOp) {
        op.recording = Recording.Pending
        toRelease.add(op.packetId)
    }

    /** [op] is over, however it ended: nobody waits for that to be stored. */
    fun over(op: PublishOp) {
        if (!op.isInStore) return
        toRelease.remove(op.packetId)
        records.note(op.entry, EntryNote.Over)
        op.entry = Records.In.NO_ENTRY
    }

    /** [op], which was never written, will not be: its [outcome] is told once "over" is stored, or [MqttOutcome.STILL_STORED] when it never is. */
    fun leave(
        op: PublishOp,
        outcome: MqttOutcome,
    ) {
        val entry = op.entry
        op.recording = Recording.Leaving(outcome)
        leaving[entry] = op
        if (records.hasRoomFor(1)) {
            records.note(entry, EntryNote.Over, Then.left(entry))
        } else {
            // More waits for the store than can be followed: nobody will hear that this one was stored.
            records.note(entry, EntryNote.Over)
            left(entry, STILL_STORED)
        }
        if (isStopped) left(entry, STILL_STORED)
    }

    private fun left(
        entry: Long,
        how: MqttOutcome,
    ) {
        val op = leaving.remove(entry) ?: return
        op.entry = Records.In.NO_ENTRY
        m.left(op, how)
    }

    /** The session is over and nothing is answered any more. */
    fun sessionOver() {
        records.answered({ if (it.action == Then.Action.Left) left(it.entry) }, { })
        for (entry in leaving.keys.toList()) left(entry, STILL_STORED)
        while (arrivalsCount > 0) byteSegmentsOf(takeArrival()).close()
    }

    private fun left(entry: Long) {
        val outcome = (leaving[entry]?.recording as? Recording.Leaving)?.outcome ?: return
        left(entry, outcome)
    }

    // ── received messages ───────────────────────────────────────────────────────────────────────────────────────────

    private fun isWindowFull(): Boolean = arrivalsCount + m.unretired() + unanswered >= window

    /** Deals with the QoS 1/2 PUBLISH [kept], whose header was peeked. */
    fun admit(
        kept: ByteSegments,
        id: Int,
        qos: Int,
        duplicate: Boolean,
        now: Nanos,
    ): Admitted {
        if (isStopped) {
            // Not stored, so not acknowledged and not handed over: the server still has it.
            kept.close()
            return Admitted.Yes
        }
        val payload = id or (qos shl 16)
        when (m.handled[id]) {
            HandledRecord.IN_PROGRESS -> {
                val orphan = m.orphan(id)
                if (orphan != null && isWindowFull()) return Admitted.PastWindow
                if (orphan != null) m.adopt(orphan, payload, now)
                kept.close()
                return Admitted.Yes
            }
            HandledRecord.DONE, HandledRecord.ABANDONED -> {
                if (duplicate) {
                    if (isWindowFull()) return Admitted.PastWindow
                    val how = if (m.handled[id] == HandledRecord.DONE) Settlement.Done else Settlement.Abandoned
                    kept.close()
                    m.reserve(payload, now, ::noPlace) { seq -> m.ring.settle(seq, how) }
                    return Admitted.Yes
                }
                // The identifier names a new message: the server is done with the one before.
                records.note(entryOf.remove(id), EntryNote.Over)
                m.handled[id] = HandledRecord.NONE
            }
        }
        if (isWindowFull()) return Admitted.PastWindow
        if (!records.hasRoomFor(1)) return Admitted.NoRoom
        when (val entry = records.arrived(kept.share(), Then.packet(Then.Action.HandOver, id, m.links, qos))) {
            Records.In.FULL -> return Admitted.NoRoom
            Records.In.STOPPED -> kept.close()
            else -> {
                entryOf[id] = entry
                m.handled[id] = HandledRecord.IN_PROGRESS
                val at = (arrivalsHead + arrivalsCount) % window
                arrivals[at] = handleOf(kept)
                arrived[at] = payload
                arrivalsCount++
            }
        }
        return Admitted.Yes
    }

    private fun takeArrival(): Long {
        val handle = arrivals[arrivalsHead]
        arrivals[arrivalsHead] = 0L
        arrivalsHead = (arrivalsHead + 1) % window
        arrivalsCount--
        return handle
    }

    private fun handOver(
        then: Then,
        now: Nanos,
    ) {
        // The link it came on ended meanwhile: it was forgotten there, and the server sends it again.
        if (then.link != m.links || arrivalsCount == 0) return
        val payload = arrived[arrivalsHead]
        val kept = byteSegmentsOf(takeArrival())
        m.reserve(payload, now, ::noPlace) { seq -> m.handOver(seq, kept) }
    }

    private fun noPlace(): Nothing = throw IllegalStateException("the window has room and the ring has none")

    /** The handler of message [id] is done and its place retired: its acknowledgement waits for the store. */
    fun handled(
        id: Int,
        qos: Int,
        reason: Int,
    ) {
        unanswered++
        records.note(entryOf[id], EntryNote.Handled, Then.packet(Then.Action.Ack, id, m.links, qos, reason))
    }

    /** Whether a whole window of places can be retired, each waiting for the store. */
    fun canRetire(): Boolean = records.hasRoomFor(window)

    /** PUBACK or PUBREC for [id] is written. PUBACK ends the exchange. */
    fun acknowledged(
        id: Int,
        qos: Int,
    ) {
        unanswered--
        if (qos == QoS.AtLeastOnce.level) records.note(entryOf.remove(id), EntryNote.Over)
    }

    /** PUBREL for [id]: PUBCOMP leaves once the message is over in the store, so that the identifier can name a new one. */
    fun serverLetGo(id: Int) = toComplete.add(id)

    /** Place [seq] of QoS 1 message [id] is about to be dropped with its link: its handler goes on. Listed first, so that a settle finds it. */
    fun leftOver(
        id: Int,
        seq: Long,
    ) {
        leftovers = leftovers + Orphan(id, seq, entryOf[id])
    }

    fun leftover(old: Long): Orphan? = leftovers.firstOrNull { it.old == old }

    fun entryOf(id: Int): Long = entryOf[id]

    /** Place [seq] of message [id] was dropped with its link, and [was] what it was. */
    fun dropped(
        id: Int,
        qos: Int,
        seq: Long,
        was: Unretired,
    ) {
        if (was == Unretired.Open) {
            // The server sends a QoS 1 message again, as a new entry; this one is over when its handler is done.
            if (qos == QoS.AtLeastOnce.level) entryOf.remove(id)
            return
        }
        leftovers = leftovers.filter { it.old != seq }
        records.note(entryOf[id], EntryNote.Handled)
    }

    /** What the link that ended leaves behind: messages it brought that are not stored yet are forgotten, for the server sends them again. */
    fun linkEnded() {
        while (arrivalsCount > 0) {
            val id = arrived[arrivalsHead] and 0xFFFF
            byteSegmentsOf(takeArrival()).close()
            records.note(entryOf.remove(id), EntryNote.Over)
            m.handled[id] = HandledRecord.NONE
        }
        unanswered = 0
        toComplete.clear()
    }

    /** The server kept nothing of the session: [orphans] finish what they handle, and everything else it sent is over. */
    fun serverForgot(orphans: Array<Orphan>) {
        for (o in orphans) {
            val _ = entryOf.remove(o.id)
        }
        entryOf.forEach { _, entry -> records.note(entry, EntryNote.Over) }
        entryOf.clear()
        leftovers = leftovers + orphans
    }

    // ── each pass ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** What the store answered since the last pass, and what the lane still has to tell it. */
    fun pass(
        link: StoreAnswers,
        now: Nanos,
    ) {
        records.answered({ then ->
            when (then.action) {
                Then.Action.HandOver -> handOver(then, now)
                Then.Action.Ack -> if (then.link == m.links) link.acknowledge(then)
                Then.Action.PubComp -> if (then.link == m.links) link.complete(then.id)
                Then.Action.PubRel -> released(then.id, link)
                Then.Action.Left -> left(then.entry)
            }
        }, { then ->
            when (then.action) {
                Then.Action.HandOver -> if (then.link == m.links && arrivalsCount > 0) byteSegmentsOf(takeArrival()).close()
                Then.Action.PubRel -> refused(then.id)
                Then.Action.Left -> left(then.entry, STILL_STORED)
                Then.Action.Ack, Then.Action.PubComp -> Unit
            }
        })
        handRestored()
        while (toRelease.size > 0 && records.hasRoomFor(1)) {
            val id = toRelease.first()
            toRelease.remove(id)
            val op = m.opFor(id)
            if (op is PublishOp) records.note(op.entry, EntryNote.PeerHasIt, Then.packet(Then.Action.PubRel, id, m.links))
            if (isStopped) refused(id)
        }
        while (toComplete.size > 0 && records.hasRoomFor(1)) {
            val id = toComplete.first()
            toComplete.remove(id)
            // Also for a message that is over already: PUBCOMP may not overtake that.
            records.note(entryOf.remove(id), EntryNote.Over, Then.packet(Then.Action.PubComp, id, m.links))
        }
        for (o in m.orphans()) {
            if (o.isNoted || !o.isDone) continue
            o.isNoted = true
            records.note(o.entry, EntryNote.Handled)
        }
        if (leftovers.any { it.isDone }) {
            for (o in leftovers) if (o.isDone) records.note(o.entry, EntryNote.Over)
            leftovers = leftovers.filter { !it.isDone }
        }
    }

    private fun released(
        id: Int,
        link: StoreAnswers,
    ) {
        val op = m.opFor(id)
        if (op !is PublishOp || op.stage != PublishOp.Stage.Released || op.recording !== Recording.Pending) return
        op.recording = Recording.Stored
        // One read on an earlier link is sent again by the resend.
        if (op.link == m.links) link.release(id)
    }

    // PUBREL without its record could deliver the message twice after a restart: it is never sent, and the server keeps waiting.
    private fun refused(id: Int) {
        val op = m.opFor(id)
        if (op is PublishOp && op.stage == PublishOp.Stage.Released) op.recording = Recording.Refused(records.whyStopped())
    }

    // ── after a restart ─────────────────────────────────────────────────────────────────────────────────────────────

    /** Knows again what the server may still name: each received message's identifier, and what is left to hand over. */
    private fun restore(inbound: List<StoredSession.Message>) {
        val open = ArrayList<StoredSession.Message>()
        for (message in inbound) {
            val delivery = m.delivery(message.packet)
            val id = delivery.fold({ 0 }, { packetId, _ -> packetId.value })
            when {
                message.progress == StoredSession.Progress.Noted -> {
                    // A later message under the identifier: this one was over for the server, and only that was not stored.
                    records.note(entryOf.remove(id), EntryNote.Over)
                    entryOf[id] = message.entry
                    m.handled[id] = HandledRecord.DONE
                    message.packet.freeNativeMemory()
                }
                delivery.qos == QoS.ExactlyOnce -> {
                    entryOf[id] = message.entry
                    m.handled[id] = HandledRecord.IN_PROGRESS
                    m.orphaned(Orphan(id, -message.entry, message.entry))
                    open += message
                }
                else -> {
                    leftovers = leftovers + Orphan(id, -message.entry, message.entry)
                    open += message
                }
            }
        }
        restored = open
    }

    private fun handRestored() {
        if (restored.isEmpty()) return
        val open = restored
        restored = emptyList()
        for (message in open) m.handOver(Seq(-message.entry), byteSegmentsOfChunk(message.packet))
    }

    companion object {
        val STILL_STORED = MqttOutcome.of(MqttOutcome.STILL_STORED, 0)
    }
}

/** Whether a session keeps its messages beyond the process. */
internal sealed interface Keeping {
    data object Nothing : Keeping

    class InStore(
        val ledger: Ledger,
    ) : Keeping
}
