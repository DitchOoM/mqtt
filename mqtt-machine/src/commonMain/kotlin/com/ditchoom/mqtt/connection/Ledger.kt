@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.client.MqttSessionLost
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement

/**
 * The order between the store and the link, for a session that keeps its messages in [records]. Nothing is told to the server
 * before the store has it: a PUBLISH of ours leaves after its record, and PUBREL after "the server has it". What the server sends is
 * [Received]'s. Lane only.
 */
internal class Ledger(
    private val m: MqttMachines<*>,
    private val records: Records.In,
) {
    /** The other half: the received messages. */
    val received = Received(m, records)

    // PUBRECs read whose note is not appended yet.
    private val toRelease = IdQueue()

    // PUBRECs read on this link whose PUBREL is not owed yet, in the order they came: PUBRELs leave in it ([MQTT-4.6.0-4]).
    private val releasing = IdQueue()

    // Messages given up before they were written, until "over" is stored.
    private val leaving = EntryWaiters<PublishOp>()

    /** One subscription as the store has it. */
    private sealed interface Filing {
        object None : Filing

        /** [entry] says [what]. */
        class Of(
            val entry: Long,
            val what: StoredSubscription,
        ) : Filing

        /** The application dropped the one of [entry], and that is noted: the server owes its answer to UNSUBSCRIBE. */
        class Dropped(
            val entry: Long,
        ) : Filing
    }

    /** The entries of one filter: the one the server holds, and the one a SUBSCRIBE that is not answered asks for. */
    private class Filed(
        var held: Filing = Filing.None,
        var asked: Filing = Filing.None,
    )

    private fun over(filing: Filing) =
        when (filing) {
            Filing.None -> Unit
            is Filing.Of -> records.note(filing.entry, EntryNote.Over)
            is Filing.Dropped -> records.note(filing.entry, EntryNote.Over)
        }

    private val subscriptions = HashMap<String, Filed>()

    fun attach(session: Session) = records.attach(session, 4 * m.wire.inboundWindow + 2 * m.sends.byId.size)

    /** [letGo] gives back what was taken over of the stored session, if no client comes of it. */
    fun heldBy(letGo: () -> Unit) = records.heldBy(letGo)

    val isStopped: Boolean get() = records.isStopped

    /** How long ago [at] was. Any thread. */
    fun ageOf(at: StoredAt) = records.age(at)

    fun age(message: StoredSession.Message) = records.age(message.at)

    fun whyStopped() = records.whyStopped()

    /** Whether the session was forgotten: nothing is stored any more. */
    val isForgotten: Boolean get() = records.isForgotten

    /** Received messages that no handler took yet. */
    fun unreadCount(): Int = received.unreadCount()

    fun endOfPass() = records.endOfPass()

    // ── our messages ────────────────────────────────────────────────────────────────────────────────────────────────

    fun publish(op: PublishOp) {
        op.recording =
            when (op.keeps) {
                PublishOp.Keeps.Message -> {
                    op.leaves = if (m.online()) Leaves.AtOnce else Leaves.Later
                    records.store(op, EntryKind.OutboundPublish.of(op.key, op.leaves), op.packet(m.memory))
                }
                PublishOp.Keeps.Identifier -> records.storeIdentifier(op, IdentifierRecord.encode(op.packetId, m.memory))
            }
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
        loss = Loss.OfAnEarlierRun
        for (s in session.subscriptions) subscriptions[s.what.filter.toString()] = Filed(Filing.Of(s.entry, s.what))
        for (s in session.dropped) subscriptions[s.what.filter.toString()] = Filed(Filing.Dropped(s.entry))
        received.restore(session)
    }

    /**
     * [op] asks for a subscription: it is stored before it is written. What the server held of the filter stays stored until it answered.
     * One that is held as it is asked for has its record already.
     */
    fun subscribing(
        op: ListOp,
        what: Files.Subscription,
    ) {
        val before = subscriptions[what.key]
        if (before != null && before.asked === Filing.None && before.held.says(what.subscription)) return
        op.recording = records.store(op, EntryKind.Subscription, what.subscription.encode(m.memory))
        if (op.entry == Records.In.NO_ENTRY) return
        val filed = subscriptions.getOrPut(what.key) { Filed() }
        over(filed.asked)
        filed.asked = Filing.Of(op.entry, what.subscription)
    }

    private fun Filing.says(subscription: StoredSubscription): Boolean = this is Filing.Of && what.isSameAs(subscription)

    /** Says for each entry of [entries] that it is over: a later one for the same filter took its place before the earlier process ended. */
    private fun superseded(entries: List<Long>) {
        for (entry in entries) records.note(entry, EntryNote.Over)
    }

    /** The server granted the filter [key] as it was asked for last. */
    fun subscribed(key: String) {
        val filed = subscriptions[key] ?: return
        if (filed.asked === Filing.None) return
        over(filed.held)
        filed.held = filed.asked
        filed.asked = Filing.None
    }

    /** What was asked for last of the filter [key] will not be: it is held as it was before, or not at all. */
    fun notSubscribed(key: String) {
        val filed = subscriptions[key] ?: return
        over(filed.asked)
        filed.asked = Filing.None
        if (filed.held === Filing.None) subscriptions.remove(key)
    }

    /** The server holds nothing of the filter [key] any more. */
    fun unsubscribed(key: String) {
        val filed = subscriptions.remove(key) ?: return
        over(filed.asked)
        over(filed.held)
    }

    // ── a subscription the application drops ────────────────────────────────────────────────────────────────────────

    /** How a [drop] or [delete] began: what it deleted, and which entry's note says that all of it is stored ([Inbound.dropStored]). */
    class Dropping(
        val messages: Int,
        val bytes: Long,
        val until: Until,
    )

    sealed interface Until {
        /** Nothing of it was in the store. */
        object Now : Until

        class Stored(
            val entry: Long,
        ) : Until
    }

    /**
     * The application drops the filter [key], and every message [which] names goes with it. The subscription's note comes first: a process
     * that ends in between finds it, and deletes the rest ([opened]). Only with [hasRoom].
     */
    fun drop(
        key: String,
        which: (Unread) -> Boolean,
    ): Dropping {
        val filed = subscriptions[key] ?: return delete(which)
        if (filed.asked !== Filing.None) {
            // Asked for again by a reader that left before the answer: one entry stands for the filter from here on.
            over(filed.held)
            filed.held = filed.asked
            filed.asked = Filing.None
        }
        val held = filed.held
        // Dropped before: that is noted, and what may be left to delete is all there is to do.
        if (held !is Filing.Of) return delete(which)
        records.note(held.entry, EntryNote.Dropped, Then.dropped(held.entry))
        filed.held = Filing.Dropped(held.entry)
        val gone = received.delete(which)
        for (one in gone.entries) received.over(one) { records.note(it, EntryNote.Over) }
        return Dropping(gone.messages, gone.bytes, Until.Stored(held.entry))
    }

    /** Every message that waits and that [which] names is deleted. It is stored once the end of the last one is: only with [hasRoom]. */
    fun delete(which: (Unread) -> Boolean): Dropping {
        val gone = received.delete(which)
        val last = gone.entries.lastOrNull() ?: return Dropping(gone.messages, gone.bytes, Until.Now)
        for (one in gone.entries) {
            received.over(one) { entry ->
                if (one === last) records.note(entry, EntryNote.Over, Then.dropped(entry)) else records.note(entry, EntryNote.Over)
            }
        }
        return Dropping(gone.messages, gone.bytes, Until.Stored(last.entry))
    }

    /** Whether an answer of the store can be waited for. */
    val hasRoom: Boolean get() = records.hasRoomFor(1)

    /** Lane: as the last pass that used the store left it. */
    val fill: StoreFill.Of get() = records.fill

    /** Any thread. */
    val fillNow: StoreFill.Of get() = records.fillNow

    /** The session's owner counts what waits: what an earlier process left is, and what [which] names is deleted. */
    fun opened(which: (Unread) -> Boolean) {
        records.most = m.inbound::mostUnread
        received.countRestored()
        superseded(m.stored.superseded)
        for (one in received.delete(which).entries) received.over(one) { records.note(it, EntryNote.Over) }
        received.tellRestored()
    }

    // ── our messages, once stored ───────────────────────────────────────────────────────────────────────────────────

    /** Those of [ops] that were stored while no link was up may be written next: a later process must know that before. */
    fun leaving(ops: List<PublishOp>) {
        // The store is forgetting the session: what never left does not leave now, whether that comes true or the store stops first.
        if (isForgotten && !isStopped) return
        for (op in ops) {
            if (op.leaves == Leaves.AtOnce || op.recording !== Recording.Stored) continue
            if (!records.hasRoomFor(1)) return
            op.leaves = Leaves.AtOnce
            op.recording = Recording.Pending
            records.note(op.entry, EntryNote.Leaving, Then.packet(Then.Action.Leaves, op.packetId, m.links))
            if (isStopped) m.sends.recorded(op, Settlement.Abandoned)
        }
    }

    private fun mayLeave(
        id: Int,
        how: Settlement,
    ) {
        val op = m.sends.opFor(id)
        if (op is PublishOp && op.stage == PublishOp.Stage.Queued) m.sends.recorded(op, how)
    }

    /**
     * The server has [op]'s message: PUBREL leaves once that is stored, behind the PUBRELs of the PUBRECs before it. Of an identifier alone
     * there is nothing to store, a restarted session says PUBREL for it in any case: it only waits its turn.
     */
    fun serverHas(op: PublishOp) {
        releasing.add(op.packetId)
        if (op.keeps == PublishOp.Keeps.Identifier) return
        op.recording = Recording.Pending
        toRelease.add(op.packetId)
    }

    /** The link ended: what waited for its turn on it is sent again on the next one. */
    fun linkEnded() {
        releasing.clear()
        received.linkEnded()
    }

    // What the next fresh session of the server means: until the first link is accepted, that it forgot what an earlier process began.
    private enum class Loss { OfAnEarlierRun, OfThisRun }

    private var loss = Loss.OfThisRun

    /** A link is accepted: the session at the server is this run's from here on. */
    fun accepted() {
        loss = Loss.OfThisRun
    }

    /** The server forgot the session, and [again] go out as new messages. */
    fun lostSession(again: List<RestoredPublish>) {
        unreleased.clear()
        for (op in again) if (op.stage == PublishOp.Stage.Released) leavesAnew(op)
        if (again.isNotEmpty() || loss == Loss.OfAnEarlierRun) records.tell { MqttSessionLost(again.size, records.at) }
    }

    /**
     * The store has noted that the server has [op]'s message, which is not so any more: a process that ends now would only say PUBREL to
     * a server that knows of no message. That it leaves is noted anew before it does ([leaving]). A note, not a second entry: a full
     * store takes it too.
     */
    private fun leavesAnew(op: RestoredPublish) {
        toRelease.remove(op.packetId)
        releasing.remove(op.packetId)
        op.leaves = Leaves.Later
        op.recording = Recording.Stored
    }

    /** [op] is over, however it ended: nobody waits for that to be stored. */
    fun over(op: PublishOp) {
        releasing.remove(op.packetId)
        if (op.entry == Records.In.NO_ENTRY) return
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
        leaving.add(entry, op) { }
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
        leaving.take(entry, { }) { left(it, how) }
    }

    private fun left(
        op: PublishOp,
        how: MqttOutcome,
    ) {
        op.entry = Records.In.NO_ENTRY
        m.sends.left(op, how)
    }

    /** The session is over and nothing is answered any more. */
    fun sessionOver() {
        records.answered({
            when (it.action) {
                Then.Action.Left -> left(it.entry)
                Then.Action.Dropped -> m.inbound.dropStored(it.entry)
                Then.Action.Forgot -> m.ending.forgottenAfterTheEnd(SessionEnding.Forgot.Done)
                else -> Unit
            }
        }, { if (it.action == Then.Action.Forgot) m.ending.forgottenAfterTheEnd(SessionEnding.Forgot.Stopped(records.whyStopped().why)) })
        leaving.takeAll { left(it, STILL_STORED) }
        received.sessionOver()
    }

    /** What handlers finished since the session was over, in a commit of its own. */
    fun handledAfterTheEnd() {
        received.handled()
        records.endOfPass()
    }

    private fun left(entry: Long) {
        leaving.take(entry, { }) { op ->
            val recording = op.recording
            if (recording is Recording.Leaving) left(op, recording.outcome)
        }
    }

    // ── the end of the session ──────────────────────────────────────────────────────────────────────────────────────────

    /** How many subscriptions the session holds. */
    val subscriptionCount: Int get() = subscriptions.size

    /** Forgets the whole session in the store; [SessionEnding.forgotten] hears how that ended. */
    fun forgetSession(): Records.In.Forgetting = records.forget()

    // ── each pass ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** What the store answered since the last pass, and what the lane still has to tell it. */
    fun pass(link: StoreAnswers) {
        records.answered({ then ->
            when (then.action) {
                Then.Action.Stored -> received.isStored(then.entry)
                Then.Action.Ack -> if (then.link == m.links) received.isNoted()
                Then.Action.PubComp -> if (then.link == m.links) link.complete(then.id)
                Then.Action.PubRel -> released(then.id)
                Then.Action.Left -> left(then.entry)
                Then.Action.Leaves -> mayLeave(then.id, Settlement.Done)
                Then.Action.Dropped -> m.inbound.dropStored(then.entry)
                Then.Action.Forgot -> m.ending.forgotten(SessionEnding.Forgot.Done)
            }
        }, { then ->
            when (then.action) {
                Then.Action.Stored -> received.isNotStored(then.entry)
                Then.Action.PubRel -> refused(then.id)
                Then.Action.Left -> left(then.entry, STILL_STORED)
                Then.Action.Leaves -> mayLeave(then.id, Settlement.Abandoned)
                Then.Action.Dropped -> m.inbound.dropLost(then.entry)
                Then.Action.Forgot -> m.ending.forgotten(SessionEnding.Forgot.Stopped(records.whyStopped().why))
                Then.Action.Ack, Then.Action.PubComp -> Unit
            }
        })
        received.pass(link)
        while (toRelease.size > 0 && records.hasRoomFor(1)) {
            val id = toRelease.first()
            toRelease.remove(id)
            val op = m.sends.opFor(id)
            if (op is PublishOp) records.note(op.entry, EntryNote.PeerHasIt, Then.packet(Then.Action.PubRel, id, m.links))
            if (isStopped) refused(id)
        }
        release(link)
    }

    private fun released(id: Int) {
        val op = m.sends.opFor(id)
        if (op !is PublishOp || op.stage != PublishOp.Stage.Released || op.recording !== Recording.Pending) return
        op.recording = Recording.Stored
    }

    /** The PUBRELs whose turn it is go to [link]: up to the first that waits for the store. One whose record was refused never leaves. */
    private fun release(link: StoreAnswers) {
        while (releasing.size > 0) {
            val id = releasing.first()
            val op = m.sends.opFor(id)
            if (op is PublishOp && op.recording === Recording.Pending) return
            releasing.remove(id)
            if (op is PublishOp && op.recording === Recording.Stored) link.release(id)
        }
    }

    /**
     * PUBREL without its record could deliver the message twice after a restart: it is not sent, and the server keeps waiting, for the next
     * run. In this one nothing more can come of the message, so it ends here.
     */
    private fun refused(id: Int) {
        val op = m.sends.opFor(id)
        if (op !is PublishOp || op.stage != PublishOp.Stage.Released || op.recording !== Recording.Pending) return
        op.recording = Recording.Refused(records.whyStopped())
        unreleased.add(id)
        m.sends.finish(op, STILL_STORED)
    }

    // Identifiers of messages that ended so: the server holds them, whatever else this run numbers.
    private val unreleased = IdSet()

    /** Whether a PUBLISH under [id] would be one the server takes for a message it waits for PUBREL of. */
    fun isUnreleased(id: Int): Boolean = id in unreleased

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
