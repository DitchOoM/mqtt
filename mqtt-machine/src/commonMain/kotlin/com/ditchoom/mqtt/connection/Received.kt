@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.MqttMessagesUnread
import com.ditchoom.mqtt.client.UnreadWhen
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLongArray

/** What a link does once the store answered; between links, nothing. */
internal interface StoreAnswers {
    /** PUBREC for [id] may leave, with [reason]. */
    fun receivedBy(
        id: Int,
        reason: Int,
    )

    fun complete(id: Int)

    fun release(id: Int)

    object NoLink : StoreAnswers {
        override fun receivedBy(
            id: Int,
            reason: Int,
        ) = Unit

        override fun complete(id: Int) = Unit

        override fun release(id: Int) = Unit
    }
}

/**
 * The received QoS 1/2 messages of a session with a store. An acknowledgement says that this side has "accepted ownership of the
 * Application Message" ([MQTT-4.3.2-4], [MQTT-4.3.3-8]; the same words in 3.1.1 §4.3.2 and §4.3.3). So at any moment exactly one answers
 * for a message:
 *
 * - **The server.** The message has its place in the ring, unacknowledged: with its handler, or (the store has no room) waiting for one.
 *   Nothing is stored. A process that ends here gets it again: the server "MUST resend any unacknowledged PUBLISH packets" to the
 *   resumed session ([MQTT-4.4.0-1]).
 * - **The store.** It could not be handled now, so it was stored and then acknowledged: nobody has subscribed to it yet in this run, or
 *   its handler is behind it or on it while too much is unacknowledged ([relieve]). It is over in the store when its handler is done.
 * - **Nobody any more.** It is handled, then acknowledged. For QoS 1 that is all: after PUBACK the identifier names a new message
 *   ([MQTT-4.3.2-5]). For QoS 2 the identifier is noted before PUBREC leaves, because until PUBREL a repetition "MUST NOT cause duplicate
 *   messages to be delivered" ([MQTT-4.3.3-10]), and the note is over before PUBCOMP leaves, because after it the identifier names a new
 *   message ([MQTT-4.3.3-12]).
 *
 * A message whose handler is ready is therefore handed over at once and costs no write at QoS 1, and at QoS 2 the note and its end, a few
 * bytes. The window that is left: the process ends after a handler and before its note, and the handler runs again.
 *
 * Acknowledgements keep the order of arrival, PUBACKs among themselves ([MQTT-4.6.0-2]) and PUBRECs among themselves ([MQTT-4.6.0-3]);
 * that is why one slow handler holds up others, and why [relieve] exists. Lane only, except where it says otherwise.
 */
internal class Received(
    private val m: MqttMachines<*>,
    private val records: Records.In,
) {
    private val window = m.wire.inboundWindow

    /** Three quarters of the window, rounded up: as many messages may be unacknowledged before unhandled ones go into the store. A window of 1 or 2 is never relieved. */
    private val unacknowledged = window - window / 4

    // ── what the server may still name ──────────────────────────────────────────────────────────────────────────────

    // Per QoS 2 identifier the server has not let go of: the entry that says so. Negative while the application is not done with that message.
    private val entryOf = EntriesById()

    // ── places: messages the server answers for ─────────────────────────────────────────────────────────────────────

    // By slot: a share of the packet of each place whose handler may still be stored away, 0 for none.
    private val shares = LongArray(window)

    // By slot: the place's number plus one, once its handler is done. Any thread.
    private val finished = AtomicLongArray(window)

    private fun slot(seq: Long) = (seq % window).toInt()

    /** The handler of place [seq] is done, and the place is settled next. Any thread. */
    fun finishing(seq: Long) = finished.storeAt(slot(seq), seq + 1)

    /** A place whose message is being stored though its handler has it. */
    private class Moving(
        val seq: Seq,
        val id: Int,
        val qos: Int,
    )

    private val moving = HashMap<Long, Moving>()

    // ── messages that wait for a handler ────────────────────────────────────────────────────────────────────────────

    /** Where a message that waits is. */
    private sealed interface Where {
        /** The server answers for it: the store had no room. */
        class AtPlace(
            val seq: Seq,
        ) : Where

        /** The server does until the store has answered. */
        class BeingStored(
            val seq: Seq,
            val entry: Long,
        ) : Where

        class Stored(
            val entry: Long,
        ) : Where
    }

    /** A message nobody could take: [packet] is the whole PUBLISH in memory of its own. */
    private class Waiting(
        val packet: ByteSegments,
        val id: Int,
        val qos: Int,
        var where: Where,
    ) {
        /** What follows once the store has it: [Offer.Now] when somebody reads it already. */
        var then = Offer.WhenReadersChange
    }

    // Those of them that are being stored, by entry; and how many the store has, and how many it has no room for.
    private val beingStored = HashMap<Long, Waiting>()
    private var unread = 0
    private var unstored = 0

    /** What the lane does with those that wait in its next pass. */
    private enum class Offer {
        /** Nothing, unless a reader changed. */
        WhenReadersChange,

        /** Offers them: one that has readers was held back only until the store had it. */
        Now,
    }

    private var offer = Offer.WhenReadersChange

    /** In arrival order; what is handed over keeps that order for each subscription. */
    private var waiting = ArrayList<Waiting>()

    // ── stored messages that a handler has ──────────────────────────────────────────────────────────────────────────

    /** Written on the lane (copy on write), read from any thread. */
    @Volatile private var withHandler: List<Orphan> = emptyList()

    /** The stored message that a handler settles as [seq]. Any thread. */
    fun stored(seq: Long): Orphan? = withHandler.firstOrNull { it.old == seq }

    // ── PUBRECs, in order ───────────────────────────────────────────────────────────────────────────────────────────

    // Identifier, reason from bit 16, and from bit 24 whether it waits for its note. A whole window more than the places can owe.
    private val pubRecs = IntArray(2 * window)
    private var pubRecsHead = 0
    private var pubRecsCount = 0

    // Notes the store answered and whose PUBREC is not taken out of the queue: they are answered in the order they were asked.
    private var notesDone = 0

    private val toComplete = IdSet()

    /** Whether a whole window of places can be retired. */
    fun canRetire(): Boolean = records.hasRoomFor(window) && pubRecsCount <= window

    // ── arriving ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether a message at [qos] is left to the server altogether: the store stopped, and it could be neither noted nor kept. */
    fun leavesToServer(
        kept: ByteSegments,
        qos: Int,
        carries: CarriedIds,
    ): Boolean = records.isStopped && (qos == QoS.ExactlyOnce.level || !m.inbound.isRead(kept, carries))

    /** Hands over [kept], which holds place [seq], or keeps it. */
    fun arrived(
        seq: Seq,
        id: Int,
        qos: Int,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ) {
        offerWaiting()
        val share = kept.share()
        when (m.inbound.ordered(seq, kept, topic, carries, From.Link)) {
            Reception.Taken -> shares[slot(seq.raw)] = handleOf(share)
            Reception.TakenForNow -> share.close()
            Reception.Waits -> {
                share.close()
                val own = m.memory.allocate(kept.size)
                own.write(kept.onlyRun())
                own.resetForRead()
                kept.close()
                val w = Waiting(byteSegmentsOfChunk(own), id, qos, Where.AtPlace(seq))
                waiting += w
                unstored++
                val _ = store(w, seq)
            }
        }
    }

    /** Stores [w], which holds place [seq]; false when the store has no room now. */
    private fun store(
        w: Waiting,
        seq: Seq,
    ): Boolean {
        if (!records.hasRoomFor(1)) return false
        val entry = records.arrived(w.packet.share())
        if (entry < 0) return false
        w.where = Where.BeingStored(seq, entry)
        beingStored[entry] = w
        unstored--
        return true
    }

    /** The server uses [id] for a new message: it is done with the one before. */
    fun namesNewMessage(id: Int) = letGoOf(entryOf.remove(id))

    /** The server let go of the identifier whose entry was [held]. */
    private fun letGoOf(held: Long) =
        when {
            held > 0 -> records.note(held, EntryNote.Over)
            held < 0 -> records.note(-held, EntryNote.Released)
            else -> Unit
        }

    // ── handing over what waited ────────────────────────────────────────────────────────────────────────────────────

    private fun offerWaiting() {
        if (waiting.isNotEmpty() && (offer == Offer.Now || m.inbound.readersChanged())) handOver()
    }

    /** Hands what waits to whoever reads it now. What stays holds back what came after it for the same readers. */
    private fun handOver() {
        offer = Offer.WhenReadersChange
        m.inbound.handingOver()
        val left = ArrayList<Waiting>()
        for (w in waiting) {
            val reception =
                when (val at = w.where) {
                    is Where.AtPlace -> handOver(at.seq, w)
                    is Where.BeingStored -> {
                        w.then = if (m.holdBack(w.packet)) Offer.Now else Offer.WhenReadersChange
                        Reception.Waits
                    }
                    is Where.Stored -> handOverStored(at.entry, w)
                }
            if (reception == Reception.Waits) left += w
        }
        waiting = left
    }

    private fun handOver(
        seq: Seq,
        w: Waiting,
    ): Reception {
        val share = w.packet.share()
        val reception = m.handOver(seq, w.packet)
        if (reception == Reception.Taken) shares[slot(seq.raw)] = handleOf(share) else share.close()
        if (reception != Reception.Waits) unstored--
        return reception
    }

    private fun handOverStored(
        entry: Long,
        w: Waiting,
    ): Reception {
        // Listed first: its handler may be done before this returns.
        val handled = Orphan(w.id, -entry, entry)
        withHandler = withHandler + handled
        val reception = m.handOver(Seq(-entry), w.packet)
        if (reception == Reception.Waits) withHandler = withHandler - handled else unread--
        return reception
    }

    // ── a handler that is behind ────────────────────────────────────────────────────────────────────────────────────

    /**
     * When more than [unacknowledged] messages are, the oldest unhandled ones are stored, their handlers keep them, and they are
     * acknowledged once stored: a slow handler does not fill the window, which all topics share.
     */
    fun relieve() {
        val tooMany = m.places.unretired() - unacknowledged
        if (tooMany <= 0 || records.isStopped) return
        for (seq in m.places.headSeq until m.places.headSeq + tooMany) {
            val at = slot(seq)
            if (finished.loadAt(at) == seq + 1 || shares[at] == 0L) continue
            if (!records.hasRoomFor(1)) return
            val packet = byteSegmentsOf(shares[at])
            val entry = records.arrived(packet.share())
            if (entry < 0) return
            packet.close()
            shares[at] = 0L
            val payload = m.places.placeOf(seq)
            moving[entry] = Moving(Seq(seq), payload and 0xFFFF, (payload ushr 16) and 3)
        }
    }

    // ── the store's answers ─────────────────────────────────────────────────────────────────────────────────────────

    /** Received message [entry] is stored: it is this side's now, and is acknowledged in its turn. */
    fun isStored(entry: Long) {
        val moved = moving.remove(entry)
        if (moved != null) return tookOver(moved, entry)
        val w = beingStored.remove(entry) ?: return
        val seq = (w.where as Where.BeingStored).seq
        w.where = Where.Stored(entry)
        if (w.then == Offer.Now) offer = Offer.Now
        unread++
        if (w.qos == QoS.ExactlyOnce.level) entryOf[w.id] = -entry
        val _ = m.places.ring.settle(seq, Settlement.Done)
        tellUnread()
    }

    /** The store stopped before received message [entry] was stored: the server still answers for it. */
    fun isNotStored(entry: Long) {
        if (moving.remove(entry) != null) return
        val w = beingStored.remove(entry) ?: return
        unstored++
        w.where = Where.AtPlace((w.where as Where.BeingStored).seq)
    }

    private fun tookOver(
        moved: Moving,
        entry: Long,
    ) {
        // Listed before the place is settled: from then on its handler finds the place settled, and this.
        val handled = Orphan(moved.id, moved.seq.raw, entry)
        withHandler = withHandler + handled
        if (m.places.ring.settle(moved.seq, Settlement.Done) == Settle.Settled) {
            if (moved.qos == QoS.ExactlyOnce.level) entryOf[moved.id] = -entry
            return
        }
        // The handler was faster: the message is handled, and acknowledged as one that never was in the store.
        withHandler = withHandler - handled
        records.note(entry, EntryNote.Over)
    }

    /** The note of a handled QoS 2 message is stored. */
    fun isNoted() {
        notesDone++
    }

    // ── acknowledging ───────────────────────────────────────────────────────────────────────────────────────────────

    /** The place of QoS 2 message [id] is retired: its PUBREC leaves once the store knows the identifier, behind the PUBRECs before it. */
    fun received(
        id: Int,
        reason: Int,
    ) {
        // PUBREC with a failure ends the exchange ([MQTT-4.3.3-9]): there is nothing to remember. 3.1.1 cannot say it.
        val ends = reason >= FAILED && m.wire.version == ProtocolVersion.V5
        val isKnown = ends || entryOf[id] != 0L
        if (!isKnown) {
            val entry = records.handled(IdentifierRecord.encode(id, m.memory), Then.packet(Then.Action.Ack, id, m.links))
            if (entry > 0) entryOf[id] = entry
        }
        pubRecs[(pubRecsHead + pubRecsCount) % pubRecs.size] = id or (reason shl 16) or (if (isKnown) 0 else WAITS)
        pubRecsCount++
    }

    /** PUBREL for [id]. True when PUBCOMP may leave now; else it leaves once the store knows that the identifier can name a new message. */
    fun serverLetGo(id: Int): Boolean {
        if (entryOf[id] == 0L) return true
        toComplete.add(id)
        return false
    }

    // ── each pass ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** The PUBRECs that may leave now go to [link]. */
    fun answer(link: StoreAnswers) {
        while (pubRecsCount > 0) {
            val next = pubRecs[pubRecsHead]
            if (next and WAITS != 0) {
                if (notesDone == 0) break
                notesDone--
            }
            link.receivedBy(next and 0xFFFF, (next ushr 16) and 0xFF)
            pubRecsHead = (pubRecsHead + 1) % pubRecs.size
            pubRecsCount--
        }
    }

    fun pass(link: StoreAnswers) {
        answer(link)
        offerWaiting()
        handled()
        while (toComplete.size > 0 && records.hasRoomFor(1)) {
            val id = toComplete.first()
            toComplete.remove(id)
            val held = entryOf.remove(id)
            val note = if (held > 0) EntryNote.Over else EntryNote.Released
            records.note(if (held > 0) held else -held, note, Then.packet(Then.Action.PubComp, id, m.links))
        }
        if (unstored == 0) return
        for (w in waiting) {
            val at = w.where
            if (at is Where.AtPlace && !store(w, at.seq)) break
        }
    }

    /** What handlers finished since the last pass, of messages whose place is gone. */
    private fun handled() {
        // QoS 2 handlers that outlived their link: the server's repetition is answered without them.
        for (o in m.places.orphans()) {
            if (o.isNoted || !o.isDone) continue
            o.isNoted = true
            note(o.id, if (o.state.load() == Orphan.ABANDONED) FAILED else 0)
        }
        if (withHandler.none { it.isDone }) return
        for (o in withHandler) {
            if (!o.isDone) continue
            if (entryOf[o.id] == -o.entry) {
                // The server may still send it again.
                records.note(o.entry, EntryNote.Handled)
                entryOf[o.id] = o.entry
            } else {
                records.note(o.entry, EntryNote.Over)
            }
        }
        withHandler = withHandler.filter { !it.isDone }
    }

    /** QoS 2 message [id] was handled, and its place is gone: the store remembers the identifier, and nobody waits for that. */
    private fun note(
        id: Int,
        reason: Int,
    ) {
        if (entryOf[id] != 0L || (reason >= FAILED && m.wire.version == ProtocolVersion.V5)) return
        val entry = records.handled(IdentifierRecord.encode(id, m.memory))
        if (entry > 0) entryOf[id] = entry
    }

    // ── a link that ends ────────────────────────────────────────────────────────────────────────────────────────────

    // Places that no handler has, until they are dropped.
    private val unhanded = HashSet<Long>()

    /** Whether place [seq] never reached a handler. */
    fun isUnhanded(seq: Long): Boolean = seq in unhanded

    /** The places are dropped next. What the server still answers for and nobody handles is forgotten here: it sends it again. */
    fun linkEnding() {
        val left = ArrayList<Waiting>()
        for (w in waiting) {
            val seq =
                when (val at = w.where) {
                    is Where.AtPlace -> at.seq
                    is Where.BeingStored -> at.seq.also { records.note(at.entry, EntryNote.Over) }
                    is Where.Stored -> {
                        left += w
                        continue
                    }
                }
            unhanded += seq.raw
            w.packet.close()
        }
        waiting = left
        beingStored.clear()
        unstored = 0
        for (entry in moving.keys) records.note(entry, EntryNote.Over)
        moving.clear()
    }

    /** Place [seq] of message [id] was dropped, and [was] what it was. */
    fun dropped(
        id: Int,
        qos: Int,
        was: Unretired,
    ) {
        if (qos == QoS.ExactlyOnce.level && was != Unretired.Open) note(id, if (was == Unretired.Abandoned) FAILED else 0)
    }

    fun linkEnded() {
        unhanded.clear()
        closeShares()
        pubRecsCount = 0
        notesDone = 0
        toComplete.clear()
    }

    private fun closeShares() {
        for (i in shares.indices) {
            if (shares[i] != 0L) byteSegmentsOf(shares[i]).close()
            shares[i] = 0L
        }
    }

    /** Place [seq] is retired: nothing of it is stored away any more. */
    fun retired(seq: Long) {
        val at = slot(seq)
        if (shares[at] == 0L) return
        byteSegmentsOf(shares[at]).close()
        shares[at] = 0L
    }

    /** The server kept nothing of the session: it names none of the identifiers any more. */
    fun serverForgot() {
        entryOf.forEach { _, entry -> letGoOf(entry) }
        entryOf.clear()
    }

    // ── after a restart ─────────────────────────────────────────────────────────────────────────────────────────────

    /** Knows again what the server may still name, and what is left to hand over. */
    fun restore(session: StoredSession) {
        for (handled in session.handled) names(handled.id, handled.entry)
        for (message in session.inbound) {
            val delivery = m.delivery(message.packet)
            val id = delivery.fold({ 0 }, { packetId, _ -> packetId.value })
            val isNamed = delivery.qos == QoS.ExactlyOnce && message.progress != StoredSession.Progress.Released
            if (message.progress == StoredSession.Progress.Handled) {
                names(id, message.entry)
                message.packet.freeNativeMemory()
                continue
            }
            if (isNamed) names(id, -message.entry)
            waiting += Waiting(byteSegmentsOfChunk(message.packet), id, delivery.qos.level, Where.Stored(message.entry))
            unread++
        }
        tellUnread(UnreadWhen.Opened)
    }

    /** The server may send the message under [id] again, whose entry is [entry]: it is answered from the record. */
    private fun names(
        id: Int,
        entry: Long,
    ) {
        // A later message under the identifier: the server was done with this one, and only that was not stored.
        letGoOf(entryOf.remove(id))
        entryOf[id] = entry
        m.places.handled[id] = HandledRecord.DONE
    }

    // ── telling ─────────────────────────────────────────────────────────────────────────────────────────────────────

    // The number of unread messages at which the observer is told next.
    private var tellAt = 1

    private fun tellUnread() {
        if (unread < tellAt) return
        while (tellAt <= unread) tellAt *= 2
        tellUnread(UnreadWhen.Arrived)
    }

    private fun tellUnread(moment: UnreadWhen) {
        val oldest = waiting.firstOrNull { it.where is Where.Stored } ?: return
        val bytes = waiting.sumOf { if (it.where is Where.Stored) it.packet.size.inWholeBytes else 0L }
        records.tell(MqttMessagesUnread(unread, bytes, m.topicOf(oldest.packet), moment, records.at))
    }

    /** The session is over: what the store has stays there for the next one. */
    fun sessionOver() {
        tellUnread(UnreadWhen.Closed)
        for (w in waiting) w.packet.close()
        waiting = ArrayList()
        closeShares()
    }

    private companion object {
        /** The reason of an acknowledgement that says no. */
        const val FAILED = 0x80

        /** In [pubRecs]: it leaves once its note is stored. */
        const val WAITS = 1 shl 24
    }
}
