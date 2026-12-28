@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MessageKey
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.StoreBrokeItsContract
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import kotlin.concurrent.atomics.AtomicInt
import kotlin.jvm.JvmInline

/** The caller's own number for one record, not used again once the record is taken. An engine hands it back to its [PlaceSettler] and reads nothing into it. */
@MqttEngineApi
@JvmInline
value class Place(
    val raw: Long,
)

/**
 * Where the engine says what became of an append. Called from any thread, also inside the append or [MqttStoreEngine.endOfPass]
 * itself, so it must not block. The engine settles a place exactly once and ignores the answer.
 */
@MqttEngineApi
fun interface PlaceSettler {
    /** [how]: [Settlement.Done] when the record is as durable as the engine promises, [Settlement.Abandoned] when the engine stopped before. */
    fun settle(
        place: Place,
        how: Settlement,
    ): Settle
}

/**
 * Opens a store. What the contract suite takes, from a `StoreMedium` in mqtt-testkit.
 *
 * **Main-safe.** [open] and [discard] may be called on any thread, an application's main thread among them, and so may [MqttStoreEngine.recover],
 * [MqttStoreEngine.read] and [MqttStoreEngine.close]. The engine moves whatever blocks (files, a database, a lock) off its caller's thread
 * itself, with a dispatcher or a thread of its own: none of them ever blocks the thread it is called on, and nobody moves it for the engine.
 */
@MqttEngineApi
fun interface MqttStoreEngineFactory {
    /**
     * Opens the store for one owner and repairs what a crash left, before the first link. It suspends while it reads files, and never blocks
     * the thread of its caller. From the moment it answers [StoreOpening.Opened], [settler] may be
     * called from any thread, the engine's own included; the engine itself is called on its owner's lane only.
     *
     * A store that is open already answers [StoreFailure.InUse] at once: it neither waits nor takes the store over.
     */
    suspend fun open(settler: PlaceSettler): StoreOpening

    /**
     * Destroys what the store holds of [session], for good, without reading it, while nobody has the store open. The application's way out
     * when the session cannot be opened ([com.ditchoom.mqtt.client.MqttStore.Kept.discardSession]), so it must work then. As [open], it
     * never blocks the thread of its caller.
     *
     * This implementation opens the store, forgets the session and closes it. That is enough for an engine that opens whatever the session's
     * own records say. **An engine that refuses to open what is damaged or of a newer format overrides it** and deletes the storage itself;
     * where sessions share that storage and cannot be told apart any more, they go together.
     */
    suspend fun discard(session: SessionKey): Discarding {
        val isDone = AtomicInt(0)
        val opened =
            when (
                val opening =
                    open { _, settled ->
                        if (settled == Settlement.Done) isDone.store(1)
                        Settle.Settled
                    }
            ) {
                is StoreOpening.Refused -> return Discarding.Refused(opening.why)
                is StoreOpening.Opened -> opening.engine
            }
        val taken = opened.forget(session, Place(0))
        opened.endOfPass()
        val stopped = opened.state
        opened.close()
        return when {
            taken is Noted.Taken && isDone.load() == 1 -> Discarding.Done
            taken is Noted.Stopped -> Discarding.Refused(atOpen(taken.why))
            stopped is StoreState.Stopped -> Discarding.Refused(atOpen(stopped.why))
            else -> Discarding.Refused(StoreFailure.StorageFailed(StoreBrokeItsContract("it did not forget a session")))
        }
    }

    private fun atOpen(why: StoreFailure.AtWork): StoreFailure.AtOpen =
        if (why is StoreFailure.AtOpen) why else StoreFailure.StorageFailed(StoreBrokeItsContract("$why"))
}

/** The answer of [MqttStoreEngineFactory.discard]. */
@MqttEngineApi
sealed interface Discarding {
    /** The store holds nothing of the session, as durably as it promises. */
    data object Done : Discarding

    /** Nothing was destroyed, or not everything: the session, or what is left of it, may still be there. */
    class Refused(
        val why: StoreFailure.AtOpen,
    ) : Discarding
}

/** The answer of [MqttStoreEngineFactory.open]. */
@MqttEngineApi
sealed interface StoreOpening {
    /** The caller owns the store until [MqttStoreEngine.close], or until its process dies. */
    class Opened(
        val engine: MqttStoreEngine,
        val tail: StoreTail,
    ) : StoreOpening

    /** Nothing was opened and nothing was changed. */
    class Refused(
        val why: StoreFailure.AtOpen,
    ) : StoreOpening
}

/** What the end of the store looked like when it was opened. */
@MqttEngineApi
sealed interface StoreTail {
    data object Clean : StoreTail

    /** A crash left an unfinished end of [bytes], never settled [Settlement.Done] at a level that survives that crash. It was cut off. */
    class CutOff(
        val bytes: Long,
    ) : StoreTail
}

/** Why a store cannot be opened, or stopped working. */
sealed interface StoreFailure {
    /** Why a client could not be opened with its store ([com.ditchoom.mqtt.client.MqttStoreRefused]). */
    sealed interface Refusal : StoreFailure

    /** Why an engine cannot open the store at all. */
    sealed interface AtOpen : Refusal

    /** The store is well, but this client cannot have this session. Never an engine's answer. */
    sealed interface OfSession : Refusal

    /** Why an open store stopped. It does not start again: close it and open it anew. */
    sealed interface AtWork : StoreFailure

    /** Another owner has it open. */
    data object InUse : AtOpen

    /** A newer version of the library wrote it, in format [found]; this one reads up to [known]. The store is untouched. */
    class NewerFormat
        @MqttEngineApi
        constructor(
            val found: Int,
            val known: Int,
        ) : AtOpen {
            override fun toString(): String = "StoreFailure.NewerFormat(found=$found, known=$known)"
        }

    /** What is stored cannot be read where no crash can have damaged it: [what] says where. Never cut off silently. */
    class Damaged
        @MqttEngineApi
        constructor(
            val what: String,
        ) : AtOpen,
            AtWork {
            override fun toString(): String = "StoreFailure.Damaged($what)"
        }

    /** The storage under the store failed with [cause]. */
    class StorageFailed
        @MqttEngineApi
        constructor(
            val cause: Throwable,
        ) : AtOpen,
            AtWork {
            override fun toString(): String = "StoreFailure.StorageFailed($cause)"
        }

    /** Its owner closed it. */
    data object Closed : AtWork

    /** The session was begun as MQTT [stored], and the client speaks [asked]: its messages are packets of the other version. */
    class OtherVersion internal constructor(
        val stored: ProtocolVersion,
        val asked: ProtocolVersion,
    ) : OfSession {
        override fun toString(): String = "StoreFailure.OtherVersion(stored=$stored, asked=$asked)"
    }

    /**
     * CONNECT asks the server for a session that ends ([com.ditchoom.mqtt.SessionPolicy.AlwaysClean], or on 5.0 a Session Expiry Interval of 0):
     * there would be nothing to go on with. Ask for a kept session, or connect without a store.
     */
    data object SessionNotKept : OfSession

    /** CONNECT names no client id: a session that is to be found again needs one. */
    data object NoClientId : OfSession

    /**
     * The unfinished publishes in the store need [needed] operations in flight, because of their number or of the packet identifiers they
     * must keep, and the client's limits allow [allowed]. Open it with a `maxInFlightOps` of at least [needed].
     */
    class OverLimits internal constructor(
        val needed: Int,
        val allowed: Int,
    ) : OfSession {
        override fun toString(): String = "StoreFailure.OverLimits(needed=$needed, allowed=$allowed)"
    }
}

/** Whether an open store still takes records. */
@MqttEngineApi
sealed interface StoreState {
    data object Working : StoreState

    /** Final: nothing more is stored, and nothing falls back to memory. */
    class Stopped(
        val why: StoreFailure.AtWork,
    ) : StoreState
}

/**
 * One thing a session keeps (a message, a subscription), by a number the session chooses. Not the packet identifier: the peer may
 * use that again while the older message under it is still being handled. A number is free again once its entry is over.
 */
@MqttEngineApi
@JvmInline
value class EntryNumber(
    val raw: Long,
)

/** What an entry is. Its bytes are stored with it, once. */
@MqttEngineApi
sealed interface EntryKind {
    /** A QoS 1/2 PUBLISH of ours. It is stored before it is sent, with the application's [key], which is replayed with it. */
    class OutboundPublish private constructor(
        val key: PublishKey,
        val leaves: Leaves,
    ) : EntryKind {
        override fun equals(other: Any?): Boolean = other is OutboundPublish && other.key == key && other.leaves == leaves

        override fun hashCode(): Int = 31 * key.hashCode() + leaves.hashCode()

        override fun toString(): String = "OutboundPublish($key, $leaves)"

        companion object {
            private val AtOnce = OutboundPublish(PublishKey.None, Leaves.AtOnce)
            private val Later = OutboundPublish(PublishKey.None, Leaves.Later)

            fun of(
                key: PublishKey,
                leaves: Leaves,
            ): OutboundPublish =
                when (key) {
                    PublishKey.None -> if (leaves == Leaves.AtOnce) AtOnce else Later
                    is MessageKey -> OutboundPublish(key, leaves)
                }
        }
    }

    /** A QoS 1/2 PUBLISH of the peer that cannot be handled now. It is stored before it is acknowledged; one that is handled first never is. */
    data object InboundPublish : EntryKind

    /**
     * What a full store takes too, so that the session can acknowledge, go on and empty it: never answered [Append.StoreFull], in no
     * [StoreLimit] and not in [MqttStoreEngine.fill]. How much there can be is bounded without a limit, for each session: one [Session]; one
     * identifier for each packet identifier of either direction, 65,535 at most; and for each topic filter the application itself subscribes
     * to, two [Subscription]s at most, the one the server holds and the one it is asked for, each as long as its filter (65,535 bytes at
     * most). Nothing a peer sends adds to that, and no message is one.
     */
    sealed interface Small : EntryKind

    /** A subscription the session holds. It is stored before it is asked for, also when the store is full: only its reader empties it. */
    data object Subscription : Small

    /** The session itself, once a server accepted it: it exists, also when it owes nothing and holds nothing else. */
    data object Session : Small

    /**
     * The packet identifier of a QoS 2 PUBLISH of ours that is not kept itself: a question, whose answer nobody waits for after a restart.
     * Stored before it is sent; a restarted session lets the peer go of the identifier with PUBREL, so that it can name another message.
     */
    data object SentIdentifier : Small

    /** The packet identifier of a QoS 2 PUBLISH of the peer that is handled, until the peer lets go of it: a repetition is not handled again. Stored before PUBREC is sent. */
    data object HandledIdentifier : Small
}

/** Whether a PUBLISH of ours can be with the peer already, which decides whether a later process may still take it back. */
@MqttEngineApi
enum class Leaves {
    /** It is sent as soon as it is stored: from then on it may have arrived. */
    AtOnce,

    /** It was stored while no link was up, and has not left before [EntryNote.Leaving] is stored. */
    Later,
}

/** What happened to an entry since it was stored. Holds no bytes. */
@MqttEngineApi
sealed interface EntryNote {
    /**
     * Our PUBLISH that was to leave [Leaves.Later] is about to, or one that the peer had ([PeerHasIt]) and forgot is about to leave as a new
     * message. Of this and [PeerHasIt] the later one counts. Stored before it is sent.
     */
    data object Leaving : EntryNote

    /** The peer has our QoS 2 PUBLISH (PUBREC seen): from now on PUBREL is sent again, not the PUBLISH. Stored before PUBREL is sent. */
    data object PeerHasIt : EntryNote

    /** The peer let go of the packet identifier of its QoS 2 PUBLISH (PUBREL seen). Stored before PUBCOMP is sent. */
    data object Released : EntryNote

    /** The application is done with the peer's message, which was stored. */
    data object Handled : EntryNote

    /**
     * The application dropped the subscription, for good, whether the server knows it yet or not: UNSUBSCRIBE is owed until it is answered.
     * Stored before UNSUBSCRIBE is sent.
     */
    data object Dropped : EntryNote

    /** Nothing is owed any more: the entry is forgotten, with every record of it, and its room is free. */
    data object Over : EntryNote
}

/** Wall-clock time, so that a Message Expiry Interval goes on while the application is not running. */
@MqttEngineApi
@JvmInline
value class StoredAt(
    val epochMillis: Long,
)

/** Which bound of a store is reached. */
sealed interface StoreLimit {
    class Entries
        @MqttEngineApi
        constructor(
            val allowed: Long,
            val held: Long,
        ) : StoreLimit {
            override fun toString(): String = "StoreLimit.Entries(allowed=$allowed, held=$held)"
        }

    class Bytes
        @MqttEngineApi
        constructor(
            val allowed: Long,
            val held: Long,
            val asked: Long,
        ) : StoreLimit {
            override fun toString(): String = "StoreLimit.Bytes(allowed=$allowed, held=$held, asked=$asked)"
        }

    /** The device has no room for [asked] bytes more. */
    class Device
        @MqttEngineApi
        constructor(
            val asked: Long,
        ) : StoreLimit {
            override fun toString(): String = "StoreLimit.Device(asked=$asked)"
        }
}

/** The answer of [MqttStoreEngine.append]. */
@MqttEngineApi
sealed interface Append {
    /** The engine owns the bytes now and settles the place after this pass ended. */
    data object Taken : Append

    /** Nothing was taken: this pass has no room left. End it and append again; the first append of a pass is never answered this. */
    data object PassFull : Append

    /** Nothing was taken, and nothing will be until this engine stores less ([StoreFull]) or is opened anew ([Stopped]). */
    sealed interface Refused : Append

    /** The store holds as much as it may. Entries that are [EntryNote.Over] make room. Never the answer for an [EntryKind.Small] one. */
    class StoreFull(
        val limit: StoreLimit,
    ) : Refused {
        override fun toString(): String = "Append.StoreFull($limit)"
    }

    /** The store stopped ([MqttStoreEngine.state]). */
    class Stopped(
        val why: StoreFailure.AtWork,
    ) : Refused {
        override fun toString(): String = "Append.Stopped($why)"
    }
}

/** The answer of [MqttStoreEngine.note] and [MqttStoreEngine.forget]. There is no "full": what frees room always has room. */
@MqttEngineApi
sealed interface Noted {
    data object Taken : Noted

    /** As [Append.PassFull]. */
    data object PassFull : Noted

    /** As [Append.Stopped]. */
    class Stopped(
        val why: StoreFailure.AtWork,
    ) : Noted
}

/** One record as [MqttStoreEngine.recover] replays it, without the entry's bytes. */
@MqttEngineApi
sealed interface StoredRecord {
    val entry: EntryNumber

    class Opened(
        override val entry: EntryNumber,
        val kind: EntryKind,
        val at: StoredAt,
        /** How many bytes [MqttStoreEngine.read] gives for it. */
        val size: Long,
    ) : StoredRecord

    class Noted(
        override val entry: EntryNumber,
        val note: EntryNote,
    ) : StoredRecord
}

/** How a recovery ended. */
@MqttEngineApi
sealed interface Recovered {
    /** The store holds nothing for the session: a new session, or one that owes nothing. */
    data object NothingStored : Recovered

    /** Every record of the session's entries was replayed, [records] of them. */
    class Replayed(
        val records: Int,
    ) : Recovered

    /** Not every record could be read. What was replayed before is no complete picture of the session. */
    class Failed(
        val why: StoreFailure.AtWork,
    ) : Recovered
}

/** The answer of [MqttStoreEngine.read]. */
@MqttEngineApi
sealed interface StoreRead<out R> {
    class Read<out R>(
        val value: R,
    ) : StoreRead<R>

    /** The session has no such entry (any more). */
    data object Gone : StoreRead<Nothing>

    class Failed(
        val why: StoreFailure.AtWork,
    ) : StoreRead<Nothing>
}

/** [MqttStoreEngine.append] was given the number of an entry that is not over yet: a mistake of the caller. */
@MqttEngineApi
class EntryNotOver(
    val entry: EntryNumber,
) : IllegalStateException() {
    override val message: String get() = "entry ${entry.raw} is still stored"
}

/**
 * Where the state of MQTT sessions lives. All members are called one at a time. [append], [note], [forget] and [endOfPass] are called on the
 * owner's lane and neither suspend nor block; [recover], [read] and [close] suspend and may be called on any thread (before the lane runs
 * it is the application's, which may be its main thread), and the engine moves their work off it itself. Places are settled from any thread.
 *
 * Contract, checked by `StoreEngineContract` in mqtt-testkit:
 * - **Settling.** The place of everything taken is settled exactly once, in append order: [Settlement.Done] after its pass ended,
 *   possibly during a later one, or [Settlement.Abandoned] as soon as the engine stops. Once a place is abandoned every later one is
 *   too, and [state] is [StoreState.Stopped].
 * - **Durability.** [Settlement.Done] means "as durable as the engine promised for that pass". The promise is the engine's own setting and
 *   may change between two passes; what was settled under a weaker one keeps only that.
 * - **Crashes.** What a store holds after a crash is a beginning of what was appended, without holes. It has everything settled
 *   [Settlement.Done], for every crash the engine promises to survive. It may have records whose place was not settled, or was
 *   [Settlement.Abandoned].
 * - **Group commit.** One pass is one commit, however many records it has. A pass without records commits nothing.
 * - **Bytes.** What was taken is the engine's, which closes it before it settles the place; what was refused stays the caller's. They may
 *   be the message's own memory, so that nothing is copied: the caller does not touch them until the place is settled.
 */
@MqttEngineApi
interface MqttStoreEngine {
    /** Any thread. */
    val state: StoreState

    /**
     * What the store holds now against what it may: everything that [Append.StoreFull] counts (messages, no [EntryKind.Small]), of every
     * session. Any thread, and cheap: it is read in every pass.
     */
    val fill: StoreFill.Of

    /**
     * Stores a new [entry] of [session] with its [bytes].
     *
     * @throws EntryNotOver when [entry] is one that is stored and not over.
     */
    fun append(
        session: SessionKey,
        entry: EntryNumber,
        kind: EntryKind,
        bytes: ByteSegments,
        at: StoredAt,
        done: Place,
    ): Append

    /** Stores what happened to [entry]. A note for an entry that is not stored changes nothing, and its place is settled all the same. */
    fun note(
        session: SessionKey,
        entry: EntryNumber,
        note: EntryNote,
        done: Place,
    ): Noted

    /** Forgets every entry of [session]. */
    fun forget(
        session: SessionKey,
        done: Place,
    ): Noted

    /** The group commit: called once per loop pass, after its last append, also when there was none. */
    fun endOfPass()

    /**
     * Replays [session]'s committed records in append order, those of entries that are over left out, and without the entries' bytes:
     * what a restarted session rebuilds itself from, and how a queue is looked at. Works while the store is in use.
     */
    suspend fun recover(
        session: SessionKey,
        each: (StoredRecord) -> Unit,
    ): Recovered

    /** Runs [block] over the bytes of a committed [entry]. They are lent: valid inside [block] only. */
    suspend fun <R> read(
        session: SessionKey,
        entry: EntryNumber,
        block: (ReadBuffer) -> R,
    ): StoreRead<R>

    /** Commits and settles what was appended, then lets go of the store: when it returns, the next owner can open it. */
    suspend fun close()
}
