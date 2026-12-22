@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.StoreFailure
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
@MqttEngineApi
public class MqttStoreStopped internal constructor(
    public val why: StoreFailure.AtWork,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
}

/**
 * The session's store has no room for a received message, for [limit]. Told once until it takes one again. Nothing is lost: the message
 * is not acknowledged, and the server keeps it; but the server sends at most its window of such messages, for every topic together.
 */
@MqttEngineApi
public class MqttStoreFull internal constructor(
    public val limit: StoreLimit,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("limit", Shown(limit.toString()))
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
    public val result: PublishResult.Unacked,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("result", Shown(result.toString()))
}

/** The store does not do its part: it did not take a publish, or it stopped before it could let go of one. */
internal class StoreUnavailable(
    val why: Append.Refused,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/StoreUnavailable($why)"
}
