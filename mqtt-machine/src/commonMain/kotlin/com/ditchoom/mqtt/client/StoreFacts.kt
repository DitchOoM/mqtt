package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoreLimit
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where

/**
 * The session's store stopped, for good, because of [why]. Told once. From now on every QoS 1/2 publish that is not stored yet is
 * answered with it and not sent; QoS 0, which is never stored, goes on. Nothing is kept in memory instead.
 */
public class MqttStoreStopped internal constructor(
    public val why: StoreFailure.AtWork,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
}

/**
 * The session's store is filling up: it holds [fill], which is past the mark the store was given ([com.ditchoom.mqtt.store.WarnAt], three
 * quarters of either bound by default). [most] says who holds most of it: a subscription, or messages no subscription is for. Once it is
 * full, no message that has to be stored is acknowledged any more ([MqttStoreFull]). Told once, and again only after the store fell below two
 * thirds of the mark. What helps: subscribe and read, [KeptSession.drop] or [KeptSession.deleteUnclaimed].
 */
public class MqttStoreNearlyFull internal constructor(
    public val fill: StoreFill.Of,
    public val most: MostUnread,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("fill", Shown(fill.toString()))
        out.put("most", most)
    }
}

private fun FactWriter.put(
    name: String,
    most: MostUnread,
) = put(name, Shown(most.toString()))

/**
 * The session's store has no room for a received message, for [limit]. Told once until it takes one again. Nothing is lost: the message
 * is not acknowledged, and the server keeps it. **But acknowledgements now stop:** they leave in the order of arrival, and the server
 * sends at most its window of unacknowledged messages, for every topic together. [most] says who holds most of the store: subscribe and
 * read it, which a full store does not refuse, or delete it ([KeptSession.drop], [KeptSession.deleteUnclaimed]), and everything goes on.
 */
public class MqttStoreFull internal constructor(
    public val limit: StoreLimit,
    public val most: MostUnread,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) {
        out.put("limit", Shown(limit.toString()))
        out.put("acknowledgements", Shown("stop"))
        out.put("most", most)
    }
}

/** When messages without a subscriber were counted. */
public enum class UnreadWhen {
    /** The client was opened: an earlier run left them. */
    Opened,

    /** Another one came. */
    Arrived,

    /** The client is over, and the store keeps them for the next run. */
    Closed,
}

/**
 * The store holds [messages] received messages, [bytes] together, that wait because the application has not subscribed to their topics in
 * this run. They were acknowledged, they count against the store's limit, and they are handed over, in order, once it subscribes, in
 * this run or a later one. [oldest] is the topic of the one that waits longest. Told when the client opens with such messages, each time
 * their number has doubled (1, 2, 4, …), and when the client is over.
 */
public class MqttMessagesUnread internal constructor(
    public val messages: Int,
    public val bytes: Long,
    public val oldest: TopicName,
    public val moment: UnreadWhen,
    override val at: Where,
) : Fact() {
    override val level: Level get() = if (moment == UnreadWhen.Opened) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.put("messages", messages.toLong())
        out.put("bytes", bytes)
        out.put("oldest", Shown(oldest.toString()))
        out.put("moment", Shown(moment.name))
    }
}

/**
 * The server does not know the session that the store kept: it expired, or the server lost it. What the server had queued for this client is
 * gone. [sentAgain] messages of an earlier run are published again as new ones; each may arrive a second time, and none is lost.
 * The subscriptions the store kept are asked for again. Told once for each session lost.
 */
public class MqttSessionLost internal constructor(
    public val sentAgain: Int,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) = out.put("sentAgain", sentAgain.toLong())
}

/**
 * A message that an earlier run left in the store ended without the server taking it, with [result]: the server refused it, its Message
 * Expiry Interval was over, or it is over what this server takes. Nobody waits for it, so the observer is told.
 */
public class MqttStoredPublishFailed internal constructor(
    public val topic: TopicName,
    /** What the application named the message when it published it: how it finds its own record of it. */
    public val key: PublishKey,
    public val result: PublishResult.Unacked,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) {
        out.put("topic", Shown(topic.toString()))
        out.put("key", Shown(key.toString()))
        out.put("result", Shown(result.toString()))
    }
}

/** A crash had left the store with an unfinished end of [bytes] bytes, never reported as stored, and it was cut off when the client opened. */
public class MqttStoreRepaired internal constructor(
    public val bytes: Long,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) = out.put("bytes", bytes)
}
