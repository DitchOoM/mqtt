package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.outcome.Failure
import kotlin.time.Duration

/** Received messages that are stored, or wait to be, and that no handler has finished: all of them, or those of one subscription. */
public sealed interface UnreadMessages {
    public object None : UnreadMessages {
        override fun toString(): String = "UnreadMessages.None"
    }

    /** [messages] whole PUBLISH packets, [bytes] together; the [oldest] came that long ago, on the wall clock. Each number is as it was when read. */
    public class Of internal constructor(
        public val messages: Int,
        public val bytes: Long,
        public val oldest: Duration,
    ) : UnreadMessages {
        override fun toString(): String = "UnreadMessages($messages, $bytes B, oldest $oldest)"
    }
}

/** Whether the application reads a kept subscription. */
public enum class ReadBy {
    /** This run subscribed to it, or is asking to. */
    ThisRun,

    /** An earlier run did, and this one has not. What comes for it is stored until this run or a later one subscribes, or the application drops it. */
    Nobody,
}

/** One subscription the store keeps, as it was when [KeptSession.subscriptions] looked. */
public class KeptSubscription internal constructor(
    public val filter: TopicFilter,
    public val readBy: ReadBy,
    /** What waits for it. A message that two kept subscriptions are for counts for both. */
    public val unread: UnreadMessages,
) {
    override fun toString(): String = "KeptSubscription($filter, read by $readBy, $unread)"
}

/** Who holds most of the messages that wait in a store, by bytes. */
public sealed interface MostUnread {
    /** None waits: what fills the store are the application's own publishes and its subscriptions. */
    public object Nobody : MostUnread {
        override fun toString(): String = "MostUnread.Nobody"
    }

    /** Those for [filter]. */
    public class Filter internal constructor(
        public val filter: TopicFilter,
        public val unread: UnreadMessages.Of,
    ) : MostUnread {
        override fun toString(): String = "MostUnread($filter, $unread)"
    }
}

/** How [KeptSession.drop] ended. */
public sealed interface DropResult {
    /** The subscription is dropped for good: that is stored, and [messages] unread messages ([bytes] together) are deleted. */
    public sealed interface Deleted : DropResult {
        public val messages: Int
        public val bytes: Long
    }

    /** A link is up, and UNSUBSCRIBE goes out on it. What the server sends until it answers is acknowledged and not kept ([Mqtt.unmatched]). */
    public class Dropped internal constructor(
        override val messages: Int,
        override val bytes: Long,
    ) : Deleted {
        override fun toString(): String = "DropResult.Dropped($messages messages, $bytes B)"
    }

    /**
     * No link is up: the server holds the subscription, and goes on queueing for it, until the next link carries UNSUBSCRIBE, in this run or
     * a later one. Nothing else has to be done.
     */
    public class DroppedOffline internal constructor(
        override val messages: Int,
        override val bytes: Long,
    ) : Deleted {
        override fun toString(): String = "DropResult.DroppedOffline($messages messages, $bytes B)"
    }

    /** The session keeps no subscription under exactly this filter, and no message that only it is for. Nothing was changed. */
    public object NotKept : DropResult {
        override fun toString(): String = "DropResult.NotKept"
    }

    /** This run reads the filter: end its `subscribe` block instead, which unsubscribes. Nothing was changed. */
    public object BeingRead : DropResult {
        override fun toString(): String = "DropResult.BeingRead"
    }

    /** The store stopped, for [why], before it had this: the next run finds the subscription and its messages. */
    public class StoreStopped internal constructor(
        public val why: StoreFailure.AtWork,
    ) : DropResult {
        override fun toString(): String = "DropResult.StoreStopped($why)"
    }

    /** The client ended, for [why], before the store said that it has this. The next run may find the subscription dropped or not: look, and drop it again. */
    public class ClientEnded internal constructor(
        public val why: Failure,
    ) : DropResult {
        override fun toString(): String = "DropResult.ClientEnded($why)"
    }
}

/** What became of the callback of [KeptSession.onChange]. */
public sealed interface KeptCallback {
    public object NotSet : KeptCallback {
        override fun toString(): String = "KeptCallback.NotSet"
    }

    public object Active : KeptCallback {
        override fun toString(): String = "KeptCallback.Active"
    }

    /** It threw [error] and is not called any more. The client goes on. */
    public class Threw internal constructor(
        public val error: Throwable,
    ) : KeptCallback {
        override fun toString(): String = "KeptCallback.Threw($error)"
    }
}

/** The callback of [KeptSession.onChange]. Not suspend and quick: it runs on the connection's thread. */
public fun interface KeptChange {
    public fun changed(kept: KeptSession)
}

/**
 * What the store keeps of this client's session: its subscriptions, what waits for each, and how full the store is. The broker goes on
 * sending for a subscription of an earlier run that this one does not read. Its messages are stored, until the store is full: then nothing
 * more is acknowledged, and the broker stops sending, on every topic. [subscriptions] shows where that begins, [MqttStoreNearlyFull] says so
 * before it hurts, and [drop] ends it. The client never drops a subscription on its own.
 *
 * ```
 * for (kept in mqtt.kept.subscriptions()) {
 *     if (kept.readBy == ReadBy.Nobody && kept.filter !in current) mqtt.kept.drop(kept.filter)
 * }
 * ```
 *
 * Everything here may be read from any thread at any time, also without an observer, and takes no lock. Without a store it is empty.
 */
public class KeptSession internal constructor(
    private val book: KeptBook,
) {
    /** The subscriptions the store keeps, those this run reads included, in no particular order. One that was dropped is not among them. */
    public fun subscriptions(): List<KeptSubscription> = book.subscriptions()

    /** Everything that waits, each message once, also what no kept subscription is for any more. */
    public val unread: UnreadMessages get() = book.unread()

    /** How full the store is. */
    public val fill: StoreFill get() = book.fill()

    /** Whether a callback is set, or threw. */
    public val callback: KeptCallback get() = book.callbackNow()

    /**
     * Calls [change] on the connection's thread, at the end of each pass in which something of this changed. It must be quick and must not
     * block. A throw ends the callback, not the client ([callback] says). Replaces an earlier one. Set it, then look once.
     */
    public fun onChange(change: KeptChange): Unit = book.onChange(this, change)

    /**
     * Drops the subscription kept under exactly [filter]: UNSUBSCRIBE is sent, now or on the next link, its record goes, and so do the unread
     * messages that no other kept subscription is for. They were acknowledged: nobody sends them again. A message that a handler has
     * already is finished. Answers once the store has it, so a restart does not bring the subscription back.
     *
     * Of a filter that is not kept, but that unread messages match which no kept subscription is for (its reader left before it read them),
     * those are deleted.
     */
    public suspend fun drop(filter: TopicFilter): DropResult = book.drop(filter)

    override fun toString(): String = "KeptSession($fill, $unread)"
}
