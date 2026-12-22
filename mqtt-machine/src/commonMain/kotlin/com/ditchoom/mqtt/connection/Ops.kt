@file:OptIn(InternalBufferApi::class, MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.AckReason
import com.ditchoom.mqtt.client.OutgoingOp
import com.ditchoom.mqtt.client.OutgoingState
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.client.PublishState
import com.ditchoom.mqtt.client.Retraction
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settlement
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * How an MQTT operation got on: a milestone (Written, Acked, Received, Completed) or how it failed (Refused with the
 * server's reason, SessionDiscarded). Bits 0-7 the reason, 8-15 the kind. Encodes [OpResult].
 */
@JvmInline
internal value class MqttOutcome(
    val raw: Long,
) {
    val kind: Int get() = ((raw ushr 8) and 0xFF).toInt()
    val reason: Int get() = (raw and 0xFF).toInt()

    /** Whether the call was refused for the link's server limits ([OVER_LIMIT], [RESEND_OVER_LIMIT]): nothing was written. */
    val refusedByLimits: Boolean get() = kind == OVER_LIMIT || kind == RESEND_OVER_LIMIT

    /** For [OVER_LIMIT] and [RESEND_OVER_LIMIT]: the limit it was over. */
    val over: OverLimit get() = OverLimit.ofOrdinal(reason)

    /** For [OVER_LIMIT] and [RESEND_OVER_LIMIT]: the number the server limited it to. */
    val limit: Long get() = raw ushr OVER_LIMIT_VALUE_SHIFT

    fun outcome(): OpResult = OpResult(raw)

    override fun toString(): String = "MqttOutcome(${NAMES[kind]}, 0x${reason.toString(16)})"

    companion object {
        const val WRITTEN = 1
        const val ACKED = 2
        const val RECEIVED = 3
        const val COMPLETED = 4
        const val ANSWERED = 5
        const val REFUSED = 6
        const val SESSION_DISCARDED = 7

        /** A SUBSCRIBE or UNSUBSCRIBE nobody wants any more, settled by the lane without being (re)written: nothing for the broker to answer. */
        const val WITHDRAWN = 10

        /** A PUBLISH never written, settled by the lane because no link was up: QoS 0 is never queued. */
        const val NOT_SENT_OFFLINE = 11

        /** A PUBLISH never written: its Message Expiry Interval ran out while it waited. */
        const val NOT_SENT_EXPIRED = 12

        /** A PUBLISH never written: its caller took it back. */
        const val NOT_SENT_TAKEN_BACK = 13

        /** Never written: the link's server limits [OverLimit] (reason), to [OVER_LIMIT_VALUE_SHIFT]: the number it limits to. */
        const val OVER_LIMIT = 8

        /** As [OVER_LIMIT], but the message was written on an earlier link: its resend is what the new link's limits refuse. */
        const val RESEND_OVER_LIMIT = 9
        const val OVER_LIMIT_VALUE_SHIFT = 16

        /** A PUBLISH written on a link that is gone, whose Message Expiry Interval ran out while no link was up. It is still owed. */
        const val EXPIRED_AFTER_WRITE = 14

        /** A PUBLISH or SUBSCRIBE never written: the store did not take it ([MqttOp.recording] says why), and nothing unstored is sent. */
        const val NOT_STORED = 15

        /** A PUBLISH never written, whose record the store has or may have, and which no "over" could be stored behind: a later session may send it. */
        const val STILL_STORED = 16
        private val NAMES =
            arrayOf(
                "?",
                "Written",
                "Acked",
                "Received",
                "Completed",
                "Answered",
                "Refused",
                "SessionDiscarded",
                "OverLimit",
                "ResendOverLimit",
                "Withdrawn",
                "NotSentOffline",
                "NotSentExpired",
                "NotSentTakenBack",
                "ExpiredAfterWrite",
                "NotStored",
                "StillStored",
            )

        fun of(
            kind: Int,
            reason: Int,
        ): MqttOutcome = MqttOutcome((kind.toLong() shl 8) or reason.toLong())

        fun of(outcome: OpResult): MqttOutcome = MqttOutcome(outcome.raw)

        /** [kind] ([OVER_LIMIT] or [RESEND_OVER_LIMIT]): the call is over [over], which the server limited to [limit]. */
        fun over(
            kind: Int,
            over: OverLimit,
            limit: Long,
        ): MqttOutcome = MqttOutcome((limit shl OVER_LIMIT_VALUE_SHIFT) or (kind.toLong() shl 8) or over.ordinal.toLong())
    }
}

/**
 * One caller operation on the session. The caller reserves a place for it ([com.ditchoom.sansio.Session.reserve]),
 * learns its packet identifier from [placed] (before anything is stored or sent: persist, then submit), and submits.
 * On the lane, [run] hands it to the machine; the machine settles it. Subclasses resume their waiter in `settled` /
 * `ended` and may follow milestones in [milestone].
 */
internal sealed class MqttOp(
    internal val machines: MqttMachines<*>,
) : Op() {
    // Read by a caller that takes a message back, on any thread; no session ever gives [NO_PLACE].
    @Volatile private var place: Long = NO_PLACE

    /** Order of the first write, for resending in the order sent. */
    internal var sentAt: Long = 0

    /** When the lane took this op in (its [run]), on the same count as [sentAt]: told apart from a link's CONNACK by it. */
    internal var ranAt: Long = 0

    /** The link whose send quota this holds: the one it was last written on. */
    internal var link: Int = 0

    internal val seq: Seq get() = Seq(place)

    /** Where its record in the store is, and the record's number there; 0 when it has none. Lane only. */
    internal var recording: Recording = Recording.None
    internal var entry: Long = 0

    /** Whether a link's pass took it in (its [run]). Lane only. */
    internal val isRan: Boolean get() = ranAt != 0L

    /** The packet identifier this place carries: the session's slot for it, plus one. */
    internal var packetId: Int = 0
        private set

    /** Records the place [session]'s `reserve` gave; answers its packet identifier. */
    fun placed(
        session: com.ditchoom.sansio.Session,
        seq: Seq,
    ): PacketId {
        place = seq.raw
        packetId = session.slot(seq) + 1
        return PacketId.of(packetId)
    }

    /** Its place is given back: a use that has none yet is not taken for the one before. */
    protected fun unplaced() {
        place = NO_PLACE
    }

    final override fun run(now: Nanos) {
        if (this is RestoredPublish && placedAt == 0L) placedBefore(now)
        if (machines.sends.ran(this)) ran()
    }

    final override fun stored(
        how: Settlement,
        now: Nanos,
    ) = machines.sends.recorded(this, how)

    /** Why the store has no record of it. Lane only, once it was finished as [MqttOutcome.NOT_STORED]. */
    internal fun notStored(): Failure =
        when (val r = recording) {
            is Recording.Refused -> r.failure()
            is Recording.Leaving, Recording.None, Recording.Pending, Recording.Stored -> throw IllegalStateException(
                "nothing refused this operation's record",
            )
        }

    /** Where it goes among the operations that wait for their first write. */
    internal open val turn: Turn get() = Turn.InOrder

    /** On the lane, once [run] handed this op to the machine. Does nothing unless overridden. */
    open fun ran() = Unit

    /** A milestone short of settling (QoS 2's PUBREC), told through the session so an abandoned op is not. On the lane. */
    open fun milestone(outcome: MqttOutcome) = Unit

    final override fun reached(milestone: OpResult) = milestone(MqttOutcome.of(milestone))

    /** What a recording keeps of the call: its kind, and a PUBLISH's QoS. The payload and topic are the caller's, lent only for the call. */
    final override fun save(into: CallBuilder) {
        when (this) {
            is PublishOp -> {
                val _ = into.kind("publish").number(qos.ordinal.toLong())
            }
            is ListOp -> {
                val _ = into.kind(if (body.type == PacketType.Subscribe) "subscribe" else "unsubscribe")
            }
            is DisconnectOp -> {
                val _ = into.kind("disconnect")
            }
        }
    }

    private companion object {
        const val NO_PLACE = -1L
    }
}

/** Where an operation goes in the queue of those that wait for their first write. */
internal enum class Turn {
    /** Before everything that waits: a SUBSCRIBE that the questions behind it need. */
    First,

    /** Behind what was submitted before it. */
    InOrder,
}

/** A PUBLISH. QoS 0 settles once written; QoS 1 at PUBACK; QoS 2 at PUBCOMP, reaching Received at PUBREC. */
internal abstract class PublishOp(
    machines: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
) : MqttOp(machines) {
    /** What this op writes; a pooled op is given a new one (or the same, reset) for each use, before it is reserved. */
    internal var body: PublishBody = body
        private set
    internal var qos: QoS = qos
        private set
    internal var stage: Stage = Stage.Queued

    /** What a store keeps of this use. Set before it is placed. */
    internal var keeps: Keeps = Keeps.Message

    /** What the application named this use. Set before it is placed. */
    internal var key: PublishKey = PublishKey.None

    /** Whether a store that has it knows that it may have left. Lane only. */
    internal var leaves: Leaves = Leaves.AtOnce

    internal enum class Keeps {
        /** The message, from before it is sent until it is over: a later process sends it if this one does not. */
        Message,

        /** Nothing but a QoS 2 identifier: whoever waits for what comes of it ends with the process. */
        Identifier,
    }

    /** When the caller placed it, on the transport's clock: what its Message Expiry Interval counts from. */
    internal var placedAt: Long = 0

    /** Whether its caller was told that it expired after it was written: once, however long the session still owes the packet. */
    internal var expiry: Expiry = Expiry.NotTold

    internal enum class Expiry { NotTold, Told }

    /** How it ends when it is given up before a link ran it. Lane only. */
    internal var givenUpAs: Int = MqttOutcome.NOT_SENT_TAKEN_BACK

    /** Whether the store has the PUBLISH, or may have it. */
    internal val isInStore: Boolean get() = entry != 0L && keeps == Keeps.Message

    /** The whole PUBLISH as it is first written, for the store, which closes it: encoded in [memory] unless the message already lies there. */
    internal open fun packet(memory: BufferFactory): ByteSegments {
        val packet = memory.allocate(body.size.bytes)
        body.write(packet, delivery(redelivery = false))
        packet.resetForRead()
        return byteSegmentsOfChunk(packet)
    }

    /** Lane: the store has closed what [packet] gave it. */
    internal open fun packetClosed() = Unit

    /**
     * Lane: a message no link ran is given up, and its place is free after this. What became of it is told by [left], now or once the
     * store has it.
     */
    protected open fun givenUp() = Unit

    /** Lane, once: a message given up before it was written ended as [outcome]; it holds no place any more. */
    internal open fun left(outcome: MqttOutcome) = Unit

    final override fun cancelled(now: Nanos) {
        givenUp()
        machines.sends.cancelled(this)
    }

    /** While no link is up and none has run it: it is settled now, or asked again when its lifetime is over. */
    final override fun offline(now: Nanos): Due = machines.sends.offline(this, now)

    /** Who decides whether the session writes this message or its caller takes it back. */
    private val claim = WriteClaim()

    internal fun generation(): Long = claim.generation()

    /** The claim's word: generation and state in one read. */
    internal fun claimWord(): Long = claim.read()

    internal fun claimOver(word: Long): Boolean = claim.isOver(word)

    internal fun claimWriting(word: Long): Boolean = claim.isWriting(word)

    /** The writer's side, before the first write: true when this message is the session's to write, false when it was taken back. */
    internal fun claimForWrite(): Boolean = claim.forWrite()

    // The newest use that is in the session's queue: only ever raised, since the thread that placed a use may say so after the next one began.
    private val submitted = AtomicLong(-1)

    /** Use [generation] is in the session's queue: from now on its take-back asks the session to give it up. */
    internal fun isSubmitted(generation: Long) {
        while (true) {
            val now = submitted.load()
            if (now >= generation || submitted.compareAndSet(now, generation)) return
        }
    }

    internal fun wasSubmitted(generation: Long): Boolean = submitted.load() >= generation

    /** Whether use [generation] was taken back, and the session is not done with it. */
    internal fun isTakenBack(generation: Long): Boolean = claim.isTakenBack(generation)

    /** Whether the caller took this use back already; the claim itself is made later, just before the write. */
    internal fun isTakenBack(): Boolean = claim.isTakenBack()

    /** The caller's side: true when this use ([generation]) was still waiting, and is now taken back. */
    internal fun claimForTakeBack(generation: Long): Boolean = claim.forTakeBack(generation)

    /** The use is over, and nothing can take it back any more. Whether it had been taken back (so its bytes are already given back). */
    internal fun claimDone(): Boolean = claim.finish()

    /** Readies a pooled op for its next use: [body] at [qos], not yet sent. Only while the op holds no place. */
    internal fun reuse(
        body: PublishBody,
        qos: QoS,
    ) {
        this.body = body
        this.qos = qos
        stage = Stage.Queued
        keeps = Keeps.Message
        key = PublishKey.None
        leaves = Leaves.AtOnce
        sentAt = 0
        link = 0
        expiry = Expiry.NotTold
        recording = Recording.None
        entry = 0
        givenUpAs = MqttOutcome.NOT_SENT_TAKEN_BACK
        unplaced()
        claim.renew()
    }

    internal fun delivery(redelivery: Boolean): Delivery {
        val id = PacketId.of(packetId)
        val d =
            when (qos) {
                QoS.AtMostOnce -> Delivery.AtMostOnce
                QoS.AtLeastOnce -> Delivery.atLeastOnce(id)
                QoS.ExactlyOnce -> Delivery.exactlyOnce(id)
            }
        return if (redelivery) d.redelivered() else d
    }

    /**
     * [Queued]: not written yet. [Sent]: written, awaiting PUBACK (QoS 1) or PUBREC (QoS 2). [Released]: PUBREC read, awaiting PUBCOMP.
     * [Held]: a QoS 2 PUBLISH written on an earlier link that the new link's limits refuse to resend. The broker may hold its packet
     * identifier, so the op keeps it, unsent, until a CONNACK without Session Present ends what the broker holds. Its caller was told.
     */
    internal enum class Stage { Queued, Sent, Released, Held }
}

/** What an earlier process left of its own messages: nobody waits for it, and it keeps the packet identifier it had. */
internal sealed class RestoredOp(
    machines: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
) : PublishOp(machines, body, qos)

/** The identifier of a QoS 2 question of an earlier process: PUBREL makes the server let go of it, whether it had the question or not. */
internal class RestoredIdentifier(
    machines: MqttMachines<*>,
) : RestoredOp(machines, NoBody, QoS.ExactlyOnce) {
    init {
        stage = Stage.Released
        keeps = Keeps.Identifier
    }

    override fun settled(outcome: OpResult) = machines.inbound.restoredIsOver()

    override fun ended(end: Failure) = Unit

    /** Never written: only its PUBREL is. */
    private object NoBody : PublishBody {
        override val size: Int get() = 0
        override val payloadBytes: Int get() = 0
        override val retain: Retain get() = Retain.NotRetained
        override val topicAlias: Int get() = 0
        override val lifetime: Lifetime get() = Lifetime.Forever

        override fun remaining(seconds: Long) = Unit

        override fun write(
            out: WriteBuffer,
            delivery: Delivery,
        ) = Unit
    }
}

/** A message of ours that an earlier process left in the store. */
internal class RestoredPublish(
    machines: MqttMachines<*>,
    private val stored: StoredPublish,
    qos: QoS,
    /** How long it was in the store before this process. */
    private val age: Duration,
) : RestoredOp(machines, stored, qos),
    OutgoingOp {
    /** Its Message Expiry Interval went on while no process ran. */
    fun placedBefore(now: Nanos) {
        placedAt = now.raw - age.inWholeNanoseconds
    }

    /** The topic it is published to. */
    val topic: TopicName = machines.topicOf(stored.packet)

    // A QoS 2 message a link's limits refuse keeps its identifier and is told now ([Stage.Held]); its end later says nothing new.
    override fun milestone(outcome: MqttOutcome) {
        if (outcome.kind == MqttOutcome.RESEND_OVER_LIMIT) machines.inbound.restoredEnded(this, outcome)
    }

    override fun settled(outcome: OpResult) {
        val how = MqttOutcome.of(outcome)
        // Taken back by the application, which knows.
        if (stage != Stage.Held && how.kind != MqttOutcome.NOT_SENT_TAKEN_BACK) machines.inbound.restoredEnded(this, how)
        val _ = claimDone()
        machines.inbound.restoredIsOver()
    }

    override fun ended(end: Failure) {
        val _ = claimDone()
    }

    override fun givenUp() = machines.inbound.restoredIsGivenUp()

    override fun left(outcome: MqttOutcome) {
        if (outcome.kind != MqttOutcome.NOT_SENT_TAKEN_BACK) machines.inbound.restoredEnded(this, outcome)
    }

    override fun released() = stored.free()

    // ── in the list of outgoing messages ────────────────────────────────────────────────────────────────────────────

    /** Whether it still counts as outgoing: until it is over or taken back. */
    val isListed: Boolean get() = !claimOver(claimWord())

    override fun outgoingState(generation: Long): OutgoingState {
        val word = claimWord()
        if (claimOver(word)) return OutgoingState.Over
        return OutgoingState.Open(
            when (stage) {
                Stage.Queued -> if (claimWriting(word)) PublishState.Open.Sending else PublishState.Open.Queued
                Stage.Sent, Stage.Held -> PublishState.Open.Written
                Stage.Released -> PublishState.Open.Acked(AckReason.NoCode)
            },
        )
    }

    override fun takeBack(generation: Long): Retraction {
        if (!claimForTakeBack(generation)) return Retraction.TooLate
        val session = machines.session
        if (session.cancelQueued(seq) != QueuedCancel.Cancelled) {
            machines.sends.lookAgain()
            session.laneWake.wake()
        }
        return Retraction.TakenBack
    }

    override fun <R> viewed(
        generation: Long,
        length: Int,
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R = if (isListed) stored.payload(gone, block) else gone()
}

/**
 * How long a message may wait before it is stale (5.0 Message Expiry Interval): whole seconds, or [Forever]. 3.1.1 has none.
 */
@JvmInline
internal value class Lifetime private constructor(
    private val raw: Long,
) {
    inline fun <R> fold(
        forever: () -> R,
        seconds: (Long) -> R,
    ): R = if (raw < 0) forever() else seconds(raw)

    companion object {
        val Forever: Lifetime = Lifetime(-1)

        fun seconds(seconds: Long): Lifetime = Lifetime(seconds)
    }
}

/** What the broker kept of the session when a link was accepted: its CONNACK's Session Present, as a type. */
internal enum class SessionAtBroker {
    /** Session Present: the broker holds the subscriptions this client's session had. */
    Kept,

    /** A fresh session: the broker holds none. */
    Lost,
}

/** What the lane does with a SUBSCRIBE or UNSUBSCRIBE it is about to write (again). */
internal sealed interface Standing {
    /** Write it. */
    object Wanted : Standing

    /** Do not: nobody wants its answer, and what it was for is undone or never was. It is settled [MqttOutcome.WITHDRAWN]. */
    object Unwanted : Standing
}

/** A SUBSCRIBE or UNSUBSCRIBE; settles with [codes] filled at its SUBACK / UNSUBACK. */
internal abstract class ListOp(
    machines: MqttMachines<*>,
    internal val body: ListBody,
) : MqttOp(machines) {
    internal var sent: Boolean = false

    /** What the store keeps of it, from before it is written. */
    internal open val files: Files get() = Files.Nothing

    /**
     * Lane, just before this is written for the first time ([sent] is false) or again after a lost link ([sent]), with what
     * the broker kept of [broker]. An UNSUBSCRIBE is worth nothing to a broker that lost the session (3.1.1 3.1.2.4, 5.0 4.1:
     * its subscriptions are in the session state). A SUBSCRIBE decides by who still reads its filter ([ClientCore]).
     */

    open fun standing(broker: SessionAtBroker): Standing =
        if (body.type == PacketType.Unsubscribe && broker == SessionAtBroker.Lost) Standing.Unwanted else Standing.Wanted

    /** While no link is up and none has run it: one nobody wants is settled now ([MqttOutcome.WITHDRAWN]), and its place is free. */
    final override fun offline(now: Nanos): Due {
        if (standing(SessionAtBroker.Kept) === Standing.Unwanted) machines.sends.finish(this, MqttOutcome.of(MqttOutcome.WITHDRAWN, 0))
        return Due.Never
    }

    /** The server's code per entry, once answered. */
    var codes: IntArray = NoCodes
        internal set

    private companion object {
        val NoCodes = IntArray(0)
    }
}

/** Our orderly end: DISCONNECT, then the link's end. Settles Written. */
internal abstract class DisconnectOp(
    machines: MqttMachines<*>,
) : MqttOp(machines)

/**
 * One word that decides, for one use of a pooled publish, whether the session writes the message or its caller takes it back:
 * `generation shl 2 or state` ([WAITING], [WRITING], [TAKEN_BACK], [DONE]). Every decision is one compare-and-set, so exactly one
 * side wins; the generation keeps a handle of an earlier use from deciding for the next one the op is reused for.
 */
internal class WriteClaim {
    private val word = AtomicLong(0)

    fun generation(): Long = word.load() ushr 2

    /** The whole word: generation and state, for a reader that wants both from one read. */
    fun read(): Long = word.load()

    /** The writer's side, before a message's first write: true when it is the writer's, false when it was taken back (or is over). */
    fun forWrite(): Boolean {
        while (true) {
            val c = word.load()
            when ((c and 3L).toInt()) {
                WAITING -> if (word.compareAndSet(c, c or WRITING.toLong())) return true
                WRITING -> return true
                else -> return false
            }
        }
    }

    /** Whether the use [word] (a [read]) is over: finished or taken back. */
    fun isOver(word: Long): Boolean = (word and 3L).toInt().let { it == TAKEN_BACK || it == DONE }

    /** Whether the use [word] (a [read]) is being written now, its first write begun. */
    fun isWriting(word: Long): Boolean = (word and 3L).toInt() == WRITING

    /** Whether this use was taken back already (a read; nothing is decided). */
    fun isTakenBack(): Boolean = (word.load() and 3L).toInt() == TAKEN_BACK

    /** Whether use [generation] is this one, taken back and not over yet (a read; nothing is decided). */
    fun isTakenBack(generation: Long): Boolean = word.load() == ((generation shl 2) or TAKEN_BACK.toLong())

    /** The caller's side: true when use [generation] was still waiting, and is now taken back. */
    fun forTakeBack(generation: Long): Boolean {
        val waiting = generation shl 2
        return word.compareAndSet(waiting, waiting or TAKEN_BACK.toLong())
    }

    /** The use is over: nothing can take it back any more. Answers whether it had been taken back; one compare-and-set decides it. */
    fun finish(): Boolean {
        while (true) {
            val c = word.load()
            if (word.compareAndSet(c, (c and 3L.inv()) or DONE.toLong())) return (c and 3L).toInt() == TAKEN_BACK
        }
    }

    /** The op's next use begins: a new generation, waiting. */
    fun renew() = word.store(((word.load() ushr 2) + 1) shl 2)

    private companion object {
        const val WAITING = 0
        const val WRITING = 1
        const val TAKEN_BACK = 2
        const val DONE = 3
    }
}
