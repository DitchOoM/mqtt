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

/** The operations of this side, across links: which identifier each holds, what waits for its first write, and how each ends. Lane only but for [lookAgain]. */
internal class SendQueue(
    private val m: MqttMachines<*>,
) {
    private val limits = m.limits
    private val inbound = m.inbound
    private val wire = m.wire
    private val keeping get() = m.keeping
    private val session get() = m.session

    /** The send queue's capacity: a power of two holding every place the session can have. */
    private val places: Int = 1 shl (Int.SIZE_BITS - (limits.maxInFlightOps - 1).countLeadingZeroBits())

    /** Ops by packet identifier: the session's slot plus one, and the session numbers slots under twice the in-flight limit. */
    internal val byId = arrayOfNulls<MqttOp>(2 * limits.maxInFlightOps)
    private val queue = arrayOfNulls<MqttOp>(places)
    private var queueHead = 0
    internal var queued = 0
        private set
    private var stamps = 0L

    /** Packet identifiers any operation of this session ever used: an ack for one that is free is late, not unknown. */
    internal val used = IdSet()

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
        if (op is PublishOp && op.qos == QoS.AtMostOnce && !m.online()) {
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

    /** Whether [op] goes on: it has its record in the store, or needs none. One the store did not take is finished. Lane only. */
    private fun isKept(op: PublishOp): Boolean {
        val keeping = keeping
        if (keeping !is Keeping.InStore || op.qos == QoS.AtMostOnce || op.recording !== Recording.None) return true
        // The server holds no QoS 1 identifier beyond the acknowledgement: there is nothing to remember.
        val needsNoRecord = op.keeps == PublishOp.Keeps.Identifier && op.qos == QoS.AtLeastOnce
        if (!needsNoRecord) {
            keeping.ledger.publish(op)
        } else if (keeping.ledger.isUnreleased(op.packetId)) {
            op.recording = Recording.Refused(keeping.ledger.whyStopped())
        }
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

    /**
     * The app ends its session: every QoS 1 and 2 publish that is not over ends, a message never written as not sent and one written as
     * possibly arrived, both [SessionEnded] to the caller. How many. The store has forgotten all of them. Lane only.
     */
    internal fun endForGood(): Int {
        var ended = 0
        keepQueued { op ->
            if (op !is PublishOp || op.stage != PublishOp.Stage.Queued) return@keepQueued true
            if (op.qos != QoS.AtMostOnce) ended++
            val _ = op.claimForWrite()
            finish(op, MqttOutcome.of(MqttOutcome.NOT_SENT_SESSION_ENDED, 0))
            false
        }
        for (i in byId.indices) {
            val op = byId[i]
            if (op !is PublishOp || op.qos == QoS.AtMostOnce) continue
            ended++
            val outcome = if (op.stage == PublishOp.Stage.Queued) MqttOutcome.NOT_SENT_SESSION_ENDED else MqttOutcome.SENT_SESSION_ENDED
            finish(op, MqttOutcome.of(outcome, 0))
        }
        return ended
    }

    /** The server did not answer the release of the identifiers: each QoS 2 PUBLISH still waiting for its first write is not sent. Lane only. */
    internal fun releaseFailed() =
        keepQueued { op ->
            if (op !is PublishOp || op.qos != QoS.ExactlyOnce || op.stage != PublishOp.Stage.Queued) return@keepQueued true
            unsent(op, MqttOutcome.of(MqttOutcome.NOT_SENT_RELEASE_FAILED, 0))
            false
        }

    /** How many QoS 1 and 2 publishes are not over: what [endForGood] would end now. Lane only. */
    internal fun unfinished(): Int = byId.count { it is PublishOp && it.qos != QoS.AtMostOnce }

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
    val store: SessionStore =
        object : SessionStore {
            override fun endOfPass(now: Nanos): Due {
                inbound.passEnded()
                m.ending.pass()
                if (takenBack.load() != 0 || now.raw >= lookAt) {
                    takenBack.store(0)
                    lookAt = Long.MAX_VALUE
                    lookAfterQueued(now)
                    if (!m.online()) lookAfterWritten(now)
                }
                val keeping = keeping
                if (keeping is Keeping.InStore) {
                    if (!m.hasLink()) keeping.ledger.pass(StoreAnswers.NoLink)
                    // Last: everything this pass has for the store is in one commit.
                    keeping.ledger.endOfPass()
                    inbound.committed()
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

    /** Whether a DISCONNECT waits in the queue. */
    internal fun disconnectQueued(): Boolean {
        for (i in 0 until queued) if (queue[(queueHead + i) % queue.size] is DisconnectOp) return true
        return false
    }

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

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        val NOT_STORED = MqttOutcome.of(MqttOutcome.NOT_STORED, 0)
    }
}
