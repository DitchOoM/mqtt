package com.ditchoom.mqtt

import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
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

    /** QoS 2: the server's PUBREC; the message will not be duplicated from here. */
    public object Received : Milestone {
        override fun toString(): String = "Received"
    }

    /** QoS 2: the server's PUBCOMP. The default milestone of QoS 2. */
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
 * A publish reached [milestone]. [reason] is the server's success code where the milestone is its answer (5.0 keeps
 * `NoMatchingSubscribers`, 0x10); `Success` otherwise and on 3.1.1. Shared instances: answering one allocates nothing.
 */
public class Published private constructor(
    public val milestone: Milestone,
    public val reason: ReasonCode,
) {
    override fun toString(): String = "Published($milestone, $reason)"

    internal companion object {
        private val milestones =
            arrayOf(PublishState.Queued, PublishState.Written, PublishState.Acked, PublishState.Received, PublishState.Completed)
        private val success = Array(milestones.size) { Published(milestones[it], ReasonCode.Success) }
        private val noMatch = Array(milestones.size) { Published(milestones[it], ReasonCode.NoMatchingSubscribers) }

        fun of(
            milestone: Milestone,
            reason: Int,
        ): Published {
            val i = milestones.indexOf(milestone)
            return when (reason) {
                0 -> success[i]
                ReasonCode.NoMatchingSubscribers.raw -> noMatch[i]
                else ->
                    Published(
                        milestone,
                        com.ditchoom.mqtt.v5.PubAckReason
                            .of(reason),
                    )
            }
        }
    }
}

/** A publish followed past its answer: [state] moves through the [PublishState]s, ending in a final one. */
public class PublishHandle internal constructor(
    public val state: StateFlow<PublishState>,
) {
    override fun toString(): String = "PublishHandle(${state.value})"
}

/** What MQTT refused for good: the same call cannot succeed as sent. The one sealed parent under [Rejected] of this module. */
public sealed interface MqttRejected : Rejected

/** What MQTT may answer later: the same call may work. The one sealed parent under [Unavailable] of this module. */
public sealed interface MqttUnavailable : Unavailable

/** The server answered a PUBLISH with a failure [reason] (5.0, 0x80 and above). Never on 3.1.1. */
public class PublishRefused(
    public val reason: ReasonCode,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/PublishRefused(reason=$reason)"
}

/** The server refused a subscribe's filter with [reason] (3.1.1's 0x80 reads as 5.0's `UnspecifiedError`). */
public class SubscribeRefused(
    public val reason: ReasonCode,
) : MqttRejected {
    override fun toString(): String = "Failure/Rejected/Mqtt/SubscribeRefused(reason=$reason)"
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
