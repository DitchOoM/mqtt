package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * Where an outgoing PUBLISH is. [Queued] (no session yet, or the server's window is full), [Sending] (with the session's
 * writer), [Written] (in the link's output), then [Acked] (QoS 1), or [Received] and [Completed] (QoS 2); or [Failed].
 */
public sealed interface PublishState {
    /** Waiting for a session or for room in the server's window. Also a [Milestone]: answers as soon as it is placed. */
    public object Queued : Milestone {
        override fun toString(): String = "Queued"
    }

    /** Handed to the session's writer. */
    public object Sending : PublishState {
        override fun toString(): String = "Sending"
    }

    /** Written to the link for the first time. The default milestone of QoS 0. */
    public object Written : Milestone {
        override fun toString(): String = "Written"
    }

    /** QoS 1: the server's PUBACK. The default milestone of QoS 1. */
    public object Acked : Milestone {
        override fun toString(): String = "Acked"
    }

    /** QoS 2: the server's PUBREC ("I have it"); the message will not be duplicated from here. The default milestone of QoS 2. */
    public object Received : Milestone {
        override fun toString(): String = "Received"
    }

    /** QoS 2: the server's PUBCOMP. Seen on a tracked handle after [Received]; the default milestone of QoS 2 is [Received]. */
    public object Completed : Milestone {
        override fun toString(): String = "Completed"
    }

    /** It did not happen, for [failure]: an [MqttRejected] or [MqttUnavailable] leaf, or the session's [com.ditchoom.outcome.End]. */
    public class Failed(
        public val failure: Failure,
    ) : PublishState {
        override fun toString(): String = "Failed($failure)"
    }
}

/** A [PublishState] a publish can wait for: [PublishState.Queued], `Written`, `Acked`, `Received` or `Completed`. */
public sealed interface Milestone : PublishState

/** [until] is not a milestone a [qos] PUBLISH reaches (QoS 0 has no Acked; QoS 1 has no Received). */
public class MilestoneOutOfReach(
    public val qos: QoS,
    public val until: Milestone,
) : IllegalArgumentException() {
    override val message: String get() = "a $qos PUBLISH never reaches $until"
}

/**
 * A publish reached [milestone]. [reason] is the server's success code where the milestone is its answer: [WireCode] 0
 * (5.0 also keeps `NoMatchingSubscribers`, 0x10). 5.0 callers read it as `ReasonCode` with `Published.reason5`
 * (`com.ditchoom.mqtt.v5`). Shared instances: answering one allocates nothing.
 */
public class Published internal constructor(
    public val milestone: Milestone,
    public val reason: WireCode,
) {
    override fun toString(): String = "Published($milestone, ${reason.name})"
}

/** A publish followed past its answer: [state] moves through the [PublishState]s, ending in a final one. */
public class PublishHandle internal constructor(
    public val state: StateFlow<PublishState>,
    private val from: Retractable,
    private val generation: Long,
) {
    /**
     * Takes the message back: [Retraction.TakenBack] when nothing of it was written (it then fails as [PublishNotSent] with
     * [PublishTakenBack], its place and its bytes go back), [Retraction.TooLate] once the session began to write it, or when it is
     * over. Decided by one compare-and-set against the session's writer: exactly one of the two wins.
     */
    public fun takeBack(): Retraction = from.takeBack(generation)

    override fun toString(): String = "PublishHandle(${state.value})"
}

/** What [PublishHandle.takeBack] did. */
public enum class Retraction {
    /** Nothing of the message was written: it will not be, and it failed as not sent. */
    TakenBack,

    /** The session began to write it, or it was over: it was left as it was. */
    TooLate,
}

/** What a [PublishHandle] takes a message back from. */
internal interface Retractable {
    fun takeBack(generation: Long): Retraction
}

/**
 * The publish never left the client: nothing of it was written to any link, so sending it again cannot duplicate it. [why] says
 * why (the shared reason: [OfflineNow], [PublishQueueFull], [MessageExpired], [PublishTakenBack], or how the session ended).
 */
public class PublishNotSent(
    public val why: Failure,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/PublishNotSent(why=$why)"
}

/**
 * The publish was written (to a link that is gone) and no acknowledgement came: it may have arrived, so sending it again may
 * duplicate it. [why] says why ([SessionDiscarded], [PublishNotResent], or how the session ended).
 */
public class PublishSentNoAck(
    public val why: Failure,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/PublishSentNoAck(why=$why)"
}

/** A QoS 0 publish while no link is up (before the first CONNACK, between links, or while the link is being replaced): QoS 0 is never queued. */
public object OfflineNow : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/OfflineNow"
}

/** A 5.0 message whose Message Expiry Interval ran out while it waited: it was dropped from the queue (§3.3.2.3.3). */
public object MessageExpired : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/MessageExpired"
}

/** The caller took the message back with [PublishHandle.takeBack]. */
public object PublishTakenBack : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/PublishTakenBack"
}

/**
 * The publish queue is full: [limit] ([Limit.QueuedSendBytes] for the total bytes, [Limit.InFlightOps] for the messages) allows
 * [allowed], [held] is in it now and this publish asked for [asked] more (its packet's bytes, or one message). Nothing was queued.
 */
public class PublishQueueFull(
    public val limit: Limit,
    public val allowed: Long,
    public val held: Long,
    public val asked: Long,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/PublishQueueFull(limit=$limit, allowed=$allowed, held=$held, asked=$asked)"
}

/** What MQTT refused for good: the same call cannot succeed as sent. The one sealed parent under [Rejected] of this module. */
public sealed interface MqttRejected : Rejected

/** What MQTT may answer later: the same call may work. The one sealed parent under [Unavailable] of this module. */
public sealed interface MqttUnavailable : Unavailable

/**
 * The server answered a PUBLISH with a failure [code] (5.0, 0x80 and above; a `PubAckReason`). Never on 3.1.1. 5.0 callers
 * read it typed with `PublishRefused.reason5` (`com.ditchoom.mqtt.v5`).
 */
public class PublishRefused(
    public val code: WireCode,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/PublishRefused(code=${code.name})"
}

/**
 * The server refused a subscribe's filter with [code]: a `SubAckReason` on 5.0, a `SubAckReturnCode` (0x80) on 3.1.1. 5.0
 * callers read it typed with `SubscribeRefused.reason5` (`com.ditchoom.mqtt.v5`).
 */
public class SubscribeRefused(
    public val code: WireCode,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/SubscribeRefused(code=${code.name})"
}

/**
 * A reader asked for [filter] with 5.0 subscription options other than the ones a reader already holds it with. The
 * server keeps one subscription per exact filter, so one set of options is all it can hold: nothing was sent, and the
 * reader that holds the filter keeps it as it was. Subscribe with the same options, or to another filter.
 */
public class FilterHeldWithOtherOptions(
    public val filter: TopicFilter,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/FilterHeldWithOtherOptions(filter=$filter)"
}

/**
 * The server's CONNACK said it takes no PUBLISH above [maximum] (5.0 Maximum QoS, §3.2.2.3.4), and this one asks for [requested].
 * Nothing was sent: a client that sends it is disconnected (0x9B), and one never lowers a QoS for the caller. Publish at or
 * below [maximum].
 */
public class QosAboveServerMaximum(
    public val requested: QoS,
    public val maximum: QoS,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/QosAboveServerMaximum(requested=$requested, maximum=$maximum)"
}

/**
 * The server's CONNACK said it keeps no retained messages (5.0 Retain Available 0, §3.2.2.3.5), and this PUBLISH asks it to.
 * Nothing was sent; the retain flag is never dropped for the caller. Publish without retain.
 */
public object RetainNotAvailable : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/RetainNotAvailable"
}

/**
 * The server's CONNACK said it takes no packet above [maximum] bytes (5.0 Maximum Packet Size, §3.2.2.3.6), and this one is
 * [size] bytes. Nothing was sent. [payloadRoom] is how many payload bytes the same publish (topic, QoS, properties) could carry within
 * [maximum], 0 or more, so a caller can shorten the payload to it; 0 for a SUBSCRIBE or UNSUBSCRIBE, which carry none.
 */
public class PacketAboveServerMaximum(
    public val size: Int,
    public val maximum: Long,
    public val payloadRoom: Int,
) : MqttRejected {
    override fun toString(): String =
        "Failure/Rejected/Mqtt/PacketAboveServerMaximum(size=$size, maximum=$maximum, payloadRoom=$payloadRoom)"
}

/**
 * The server's CONNACK said it takes topic aliases only up to [maximum] (5.0 Topic Alias Maximum, §3.2.2.3.8; 0 takes none),
 * and this PUBLISH carries [alias]. Nothing was sent. Publish with an alias of at most [maximum], or without one.
 */
public class TopicAliasAboveServerMaximum(
    public val alias: Int,
    public val maximum: Int,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/TopicAliasAboveServerMaximum(alias=$alias, maximum=$maximum)"
}

/**
 * The server's CONNACK said it takes no wildcard subscription (5.0 Wildcard Subscription Available 0, §3.2.2.3.11), and the
 * filter has one. Nothing was sent. Subscribe to exact topics.
 */
public object WildcardsNotAvailable : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/WildcardsNotAvailable"
}

/**
 * The server's CONNACK said it takes no shared subscription (5.0 Shared Subscription Available 0, §3.2.2.3.13), and the
 * filter is one. Nothing was sent. Subscribe to the topic without `$share`.
 */
public object SharedSubscriptionsNotAvailable : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/SharedSubscriptionsNotAvailable"
}

/**
 * This PUBLISH was sent on an earlier link and the session was kept (Session Present), so it is owed again (§4.4), but the new
 * link's server limits what a client may send: [because] says which, with the facts. Nothing was sent. The server may or may not
 * have received it before. Another connection could take it; publishing it again may work.
 */
public class PublishNotResent(
    public val because: MqttRejected,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/PublishNotResent(because=$because)"
}

/**
 * The server refused CONNECT with [code] (a `ConnAckReason` on 5.0, a `ConnectReturnCode` on 3.1.1) for a reason that does
 * not pass: bad credentials, a refused client id, a banned client. The session does not dial again.
 */
public class ConnectRefused(
    public val code: WireCode,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/ConnectRefused(code=${code.name})"
}

/**
 * It was sent, then the server started a fresh session (CONNACK without Session Present): the server forgot it, and it is
 * not sent again. It may or may not have been delivered. Publishing it again may work.
 */
public object SessionDiscarded : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/SessionDiscarded"
}

/**
 * The session had no room for a call that held one of its [limit] places. The client counts its places so this does not
 * happen; the call was not sent and nothing changed, so the same call may work.
 */
public class SessionOverfull(
    public val limit: Int,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/SessionOverfull(limit=$limit)"
}

/** The server refused CONNECT with [code] for a reason that may pass (server unavailable or busy, quota or rate exceeded): dial again. */
public class ConnectRefusedForNow(
    public val code: WireCode,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/ConnectRefusedForNow(code=${code.name})"
}

/** A message handler that did not finish: its QoS 1/2 message was acknowledged with a failure and is not redelivered. */
public sealed interface HandlerFailure {
    /** The topic the message was published to. */
    public val topic: TopicName

    /** The handler threw: [failure] carries what. */
    public class Threw(
        override val topic: TopicName,
        public val failure: End.Threw,
    ) : HandlerFailure {
        override fun toString(): String = "HandlerFailure.Threw($topic, $failure)"
    }

    /** The handler ran past its subscription's [bound] and was cancelled. */
    public class TimedOut(
        override val topic: TopicName,
        public val bound: Duration,
    ) : HandlerFailure {
        override fun toString(): String = "HandlerFailure.TimedOut($topic, $bound)"
    }
}
