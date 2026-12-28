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

/** The places of the received QoS 1/2 messages, across links: their order, what became of each, and the handlers that outlive a link. */
internal class Places(
    private val m: MqttMachines<*>,
) {
    private val wire = m.wire
    private val keeping get() = m.keeping
    private val session get() = m.session
    internal lateinit var ring: OrderedRing

    /** Whether the first link was there, and the ring with it. */
    internal val isOpen: Boolean get() = ::ring.isInitialized

    internal val handled = HandledRecord()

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

    private companion object {
        val NO_ORPHANS = arrayOf<Orphan>()
    }
}
