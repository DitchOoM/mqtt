@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MostUnread
import com.ditchoom.mqtt.client.MqttStoreFull
import com.ditchoom.mqtt.client.MqttStoreNearlyFull
import com.ditchoom.mqtt.client.MqttStoreStopped
import com.ditchoom.mqtt.client.StoreIsFull
import com.ditchoom.mqtt.client.StoreIsStopped
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Where a PUBLISH or SUBSCRIBE of ours is in the store. */
internal sealed interface Recording {
    /** It has no record: QoS 0, or a session that keeps nothing. */
    data object None : Recording

    /** The store has the record and did not answer yet. What depends on it waits. */
    data object Pending : Recording

    /** As durable as the store promises. */
    data object Stored : Recording

    /** The store did not take the record, so there is none; or it stopped, and what it has cannot be added to. */
    class Refused(
        private val why: Append.Refused,
    ) : Recording {
        fun failure(): Failure = why.failure()
    }

    /** It will not be sent: its end is being stored, and its caller is told [outcome] once it is. */
    class Leaving(
        val outcome: MqttOutcome,
    ) : Recording
}

/** What a caller is told of it. */
internal fun Append.Refused.failure(): Failure =
    when (this) {
        is Append.StoreFull -> StoreIsFull(limit)
        is Append.Stopped -> StoreIsStopped(why)
    }

/** The wall clock, for what outlives the process. */
internal fun interface WallClock {
    fun now(): StoredAt
}

/**
 * What the lane does once a note or a received message is stored, in one Long: the [action] in bits 0-2, then for a packet the
 * identifier (3-18) and the number of the link it belongs to (19-52), or for [Action.Left], [Action.Dropped] and [Action.Stored] the entry (3-62).
 */
@JvmInline
internal value class Then(
    val raw: Long,
) {
    enum class Action { Stored, Ack, PubComp, PubRel, Left, Leaves, Dropped, Forgot }

    val action: Action get() = Action.entries[(raw and 7L).toInt()]
    val id: Int get() = ((raw ushr 3) and 0xFFFF).toInt()
    val link: Int get() = (raw ushr 19).toInt()
    val entry: Long get() = raw ushr 3

    companion object {
        fun packet(
            action: Action,
            id: Int,
            link: Int,
        ): Then = Then(action.ordinal.toLong() or (id.toLong() shl 3) or (link.toLong() shl 19))

        fun left(entry: Long): Then = Then(Action.Left.ordinal.toLong() or (entry shl 3))

        fun dropped(entry: Long): Then = Then(Action.Dropped.ordinal.toLong() or (entry shl 3))

        fun stored(entry: Long): Then = Then(Action.Stored.ordinal.toLong() or (entry shl 3))

        /** The store answered for the end of the session. */
        fun forgot(): Then = Then(Action.Forgot.ordinal.toLong())
    }
}

/** What the session keeps beyond the process. */
internal sealed interface Records {
    val lives: StateLives

    /** Nothing. */
    data object None : Records {
        override val lives: StateLives get() = StateLives.WithClient
    }

    /**
     * The messages it owes, in [engine], under [key]. The engine's settler is [settle]; everything else is the lane's. A record of
     * one of our messages is answered through the session's own operation ([Session.stored]); what a note or a received message
     * waits for comes back in append order through [answered].
     */
    class In(
        private val engine: MqttStoreEngine,
        private val key: SessionKey,
        private val clock: WallClock,
        internal val watch: Watch,
        /** What its facts name the session by. */
        val at: Where.Session,
        /** What the store held for [key] when it was opened. */
        val stored: StoredSession,
        warnAt: WarnAt = WarnAt.ThreeQuarters,
        /** What the transport's own config observes, a flight recorder for one: it is told the same. */
        internal val config: Watch = Watch.Off,
    ) : Records {
        override val lives: StateLives get() = StateLives.InStore

        internal sealed interface Link {
            object No : Link

            class To(
                val session: Session,
                val answers: OrderedRing,
            ) : Link
        }

        private var to: Link = Link.No
        private var lastEntry = stored.lastEntry

        // Answers the lane waits for, and the number the ring gives the next one.
        private var waiting = 0
        private var nextAnswer = 0L

        /** Whether the observer was told that the store stopped. */
        private enum class Told { NotYet, Once }

        private var stop = Told.NotYet

        /** Whether the session's records are still taken: after the app ended the session, nothing is, so no record of it can be left behind. */
        private enum class Phase { Open, Forgotten }

        private var phase = Phase.Open

        /** Whether the session was forgotten: nothing is stored any more. Lane. */
        val isForgotten: Boolean get() = phase == Phase.Forgotten

        fun attach(
            session: Session,
            answers: Int,
        ) {
            if (to is Link.No) to = Link.To(session, OrderedRing(answers, session.laneWake))
        }

        private var letGo: () -> Unit = {}

        /** From now on [letGo] gives back what the machines took over of [stored]. */
        fun heldBy(letGo: () -> Unit) {
            this.letGo = letGo
        }

        /** No client came of it: every packet of [stored] is given back, by whoever has it by now. */
        fun letGo() {
            letGo.invoke()
            stored.free()
        }

        internal fun link(): Link.To =
            when (val now = to) {
                is Link.To -> now
                Link.No -> throw IllegalStateException("the store is used before the session is there")
            }

        /** The store settled [place]. Any thread. */
        fun settle(
            place: Place,
            how: Settlement,
        ): Settle {
            val number = place.raw ushr 2
            return when ((place.raw and 3L).toInt()) {
                OF_OPERATION -> link().session.stored(StorePlace(number), how)
                OF_ANSWER -> link().answers.settle(Seq(number), how)
                else -> Settle.Settled
            }
        }

        fun now(): StoredAt = clock.now()

        /** How long ago [at] was, on the wall clock; a clock that went back since makes it now. */
        fun age(at: StoredAt): Duration = (clock.now().epochMillis - at.epochMillis).coerceAtLeast(0).milliseconds

        val isStopped: Boolean get() = engine.state is StoreState.Stopped

        /** Whether [n] more answers can be waited for. */
        fun hasRoomFor(n: Int): Boolean = link().answers.capacity - waiting >= n

        /** Stores [op]'s [bytes], a new entry of [kind]. */
        fun store(
            op: MqttOp,
            kind: EntryKind,
            bytes: ByteSegments,
        ): Recording {
            val entry = ++lastEntry
            val place = Place((link().session.storing(op.seq).raw shl 2) or OF_OPERATION.toLong())
            val answer = append(entry, kind, bytes, place)
            return when (answer) {
                Append.Taken -> {
                    op.entry = entry
                    Recording.Pending
                }
                Append.PassFull -> Recording.Refused(stopped(noRoomInANewPass()))
                is Append.StoreFull -> Recording.Refused(answer)
                is Append.Stopped -> Recording.Refused(stopped(answer.why))
            }
        }

        /**
         * Stores that the session exists, as [bytes]. Nobody waits for the answer: whatever the server may hold for the session is
         * stored behind this, and a store holds a beginning of what it was given. False when the store stopped.
         */
        fun begin(bytes: ByteSegments): Boolean = small(EntryKind.Session, bytes, Place(OF_NOBODY.toLong())) != STOPPED

        /** Stores a received PUBLISH, [packet]; [Then.stored] with its entry is answered. The entry's number, [FULL] or [STOPPED]. Only with [hasRoomFor] one more. */
        fun arrived(packet: ByteSegments): Long {
            val entry = lastEntry + 1
            return awaiting(Then.stored(entry)) { place ->
                when (val answer = append(entry, EntryKind.InboundPublish, packet, place)) {
                    Append.Taken -> {
                        fullness = Told.NotYet
                        entry.also { lastEntry = it }
                    }
                    Append.PassFull -> STOPPED.also { stopped(noRoomInANewPass()) }
                    is Append.StoreFull -> FULL.also { full(answer) }
                    is Append.Stopped -> STOPPED.also { stopped(answer.why) }
                }
            }
        }

        /** Stores that the QoS 2 message under the identifier in [bytes] is handled; [then] is answered. The entry's number or [STOPPED]. Only with [hasRoomFor] one more. */
        fun handled(
            bytes: ByteSegments,
            then: Then,
        ): Long = awaiting(then) { place -> small(EntryKind.HandledIdentifier, bytes, place) }

        /** As the other; nobody waits for the answer. */
        fun handled(bytes: ByteSegments): Long = small(EntryKind.HandledIdentifier, bytes, Place(OF_NOBODY.toLong()))

        private fun small(
            kind: EntryKind.Small,
            bytes: ByteSegments,
            place: Place,
        ): Long {
            when (val answer = append(++lastEntry, kind, bytes, place)) {
                Append.Taken -> return lastEntry
                Append.PassFull -> stopped(noRoomInANewPass())
                is Append.StoreFull -> stopped(StoreFailure.StorageFailed(StoreBrokeItsContract("it had no room for $kind")))
                is Append.Stopped -> stopped(answer.why)
            }
            return STOPPED
        }

        /** Notes [note] of [entry]; [then] is answered. Only with [hasRoomFor] one more. */
        fun note(
            entry: Long,
            note: EntryNote,
            then: Then,
        ) {
            val _ = awaiting(then) { place -> if (noted(entry, note, place)) entry else STOPPED }
        }

        /** Notes [note] of [entry]; nobody waits for the answer. */
        fun note(
            entry: Long,
            note: EntryNote,
        ) {
            if (entry != NO_ENTRY) noted(entry, note, Place(OF_NOBODY.toLong()))
        }

        // The ring's next number is given to the engine first and reserved once the record is taken: no place is settled before the pass
        // it was taken in has ended, so none is settled too early.
        private inline fun awaiting(
            then: Then,
            append: (Place) -> Long,
        ): Long {
            val entry = append(Place((nextAnswer shl 2) or OF_ANSWER.toLong()))
            if (entry < 0) return entry
            return link().answers.reserve(then.raw, Nanos(0), { throw IllegalStateException("no room for the answer to a record") }) {
                nextAnswer++
                waiting++
                entry
            }
        }

        /** The answer for what comes after the session was forgotten: nothing is taken, and the observer is not told of a store that works. */
        private fun forgottenAnswer(): Append.Stopped = Append.Stopped(StoreFailure.Closed)

        private fun append(
            entry: Long,
            kind: EntryKind,
            packet: ByteSegments,
            place: Place,
        ): Append {
            if (phase == Phase.Forgotten) {
                packet.close()
                return forgottenAnswer()
            }
            use = Use.Used
            val at = clock.now()
            var answer = engine.append(key, EntryNumber(entry), kind, packet, at, place)
            if (answer is Append.PassFull) {
                engine.endOfPass()
                answer = engine.append(key, EntryNumber(entry), kind, packet, at, place)
            }
            if (answer !is Append.Taken) packet.close()
            return answer
        }

        private fun noted(
            entry: Long,
            note: EntryNote,
            place: Place,
        ): Boolean {
            if (phase == Phase.Forgotten) return false
            use = Use.Used
            var answer = engine.note(key, EntryNumber(entry), note, place)
            if (answer is Noted.PassFull) {
                engine.endOfPass()
                answer = engine.note(key, EntryNumber(entry), note, place)
            }
            when (answer) {
                Noted.Taken -> return true
                Noted.PassFull -> stopped(noRoomInANewPass())
                is Noted.Stopped -> stopped(answer.why)
            }
            return false
        }

        /** What [forget] came to. */
        internal sealed interface Forgetting {
            /** The store took it: [Then.forgot] is answered once it is as durable as the store promises. From now on nothing is stored. */
            object Taken : Forgetting

            /** The answers it would wait for have no room: ask again after the next pass. */
            object NoRoom : Forgetting

            class Stopped(
                val why: StoreFailure.AtWork,
            ) : Forgetting
        }

        /**
         * Forgets the whole session in one record: a crash leaves all of it or none. Behind it nothing is taken, so no record of the
         * session can be written after it. [Then.forgot] is answered. Only once.
         */
        fun forget(): Forgetting {
            if (!hasRoomFor(1)) return Forgetting.NoRoom
            use = Use.Used
            var stoppedBy: StoreFailure.AtWork? = null
            val entry =
                awaiting(Then.forgot()) { place ->
                    var answer = engine.forget(key, place)
                    if (answer is Noted.PassFull) {
                        engine.endOfPass()
                        answer = engine.forget(key, place)
                    }
                    when (answer) {
                        Noted.Taken -> NO_ENTRY
                        Noted.PassFull -> STOPPED.also { stoppedBy = noRoomInANewPass() }
                        is Noted.Stopped -> STOPPED.also { stoppedBy = answer.why }
                    }
                }
            val why = stoppedBy
            if (why != null || entry < 0) return Forgetting.Stopped(stopped(why ?: noRoomInANewPass()).why)
            phase = Phase.Forgotten
            // Nothing that follows is a failure of the store: it is the session that is gone.
            stop = Told.Once
            return Forgetting.Taken
        }

        /** What was answered since the last call, in order: [done], or [lost] when the store stopped before it was stored. */
        inline fun answered(
            done: (Then) -> Unit,
            lost: (Then) -> Unit,
        ) {
            link().answers.retire { payload, how ->
                waiting--
                use = Use.Used
                if (how == Settlement.Done) {
                    done(Then(payload))
                } else {
                    whyStopped()
                    lost(Then(payload))
                }
            }
        }

        /** The store took a record and abandoned it: why it stopped, told once. */
        fun whyStopped(): Append.Stopped =
            when (val state = engine.state) {
                is StoreState.Stopped -> stopped(state.why)
                StoreState.Working -> stopped(StoreFailure.StorageFailed(StoreBrokeItsContract("it abandoned a record and works on")))
            }

        private fun stopped(why: StoreFailure.AtWork): Append.Stopped {
            if (stop == Told.NotYet) {
                stop = Told.Once
                tell { MqttStoreStopped(why, at) }
            }
            return Append.Stopped(why)
        }

        private fun noRoomInANewPass() = StoreFailure.StorageFailed(StoreBrokeItsContract("a new pass had no room"))

        /** Stores the identifier of [op]'s PUBLISH, in [bytes]. */
        fun storeIdentifier(
            op: PublishOp,
            bytes: ByteSegments,
        ): Recording = store(op, EntryKind.SentIdentifier, bytes)

        /** Whether the observer was told that the store is full: once until it took a message again. */
        private var fullness = Told.NotYet

        private fun full(why: Append.StoreFull) {
            if (fullness == Told.Once) return
            fullness = Told.Once
            tell { MqttStoreFull(why.limit, most(), at) }
        }

        /** Who holds most of the messages that wait. */
        var most: () -> MostUnread = { MostUnread.Nobody }

        /** Any thread. */
        val fillNow: StoreFill.Of get() = engine.fill

        /** Lane: how full the store was at the end of the last pass that had to do with it; the same object until the next such pass. */
        var fill: StoreFill.Of = engine.fill
            private set

        // Whether the store was given something, or answered, since [fill] was read: a pass that has nothing to do with it costs nothing.
        internal enum class Use { Idle, Used }

        internal var use = Use.Used

        // How full is too full; and whether the observer was told, since the store was last clearly below that.
        private val warnEntries = warnAt.of(engine.fill.bounds.entries)
        private val warnBytes = warnAt.of(engine.fill.bounds.bytes)
        private var nearlyFull = Told.NotYet

        private fun warn() {
            val now = fill
            when (nearlyFull) {
                Told.NotYet ->
                    if (now.entries >= warnEntries || now.bytes >= warnBytes) {
                        nearlyFull = Told.Once
                        tell { MqttStoreNearlyFull(now, most(), at) }
                    }
                Told.Once -> if (now.entries < clearlyBelow(warnEntries) && now.bytes < clearlyBelow(warnBytes)) nearlyFull = Told.NotYet
            }
        }

        private fun clearlyBelow(mark: Long): Long = (mark - mark / 3).coerceAtLeast(1)

        /** Tells the observer. */
        inline fun tell(make: () -> Fact) {
            watch.tell { make() }
            config.tell { make() }
        }

        fun endOfPass() {
            engine.endOfPass()
            if (use == Use.Idle) return
            use = Use.Idle
            fill = engine.fill
            warn()
        }

        companion object {
            const val NO_ENTRY = 0L

            /** [arrived]: the store is full. */
            const val FULL = -1L

            /** [arrived]: the store stopped. */
            const val STOPPED = -2L

            private const val OF_OPERATION = 0
            private const val OF_ANSWER = 1
            private const val OF_NOBODY = 2
        }
    }
}

/** An engine did what [MqttStoreEngine] rules out. */
internal class StoreBrokeItsContract(
    override val message: String,
) : IllegalStateException()
