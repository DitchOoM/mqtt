package com.ditchoom.mqtt

import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.call.HandlerFailed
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

    /** It did not happen, for [failure]. */
    public class Failed(
        public val failure: PublishFailure,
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

/** Why a publish did not happen. Each leaf is in exactly one of sans-io's three groups. */
public sealed interface PublishFailure {
    /** The server answered with a failure [reason] (5.0, 0x80 and above). Never on 3.1.1. */
    public class Refused(
        public val reason: ReasonCode,
    ) : PublishFailure,
        Failure.Rejected {
        override val kind: FailureKind get() = FailureKind.Refused

        override fun toString(): String = "PublishFailure.Refused($reason)"
    }

    /**
     * It was sent, then the server started a fresh session (CONNACK without Session Present): the server forgot it, and
     * it is not sent again. It may or may not have been delivered. Publishing it again may work.
     */
    public object SessionDiscarded : PublishFailure, Failure.Unavailable {
        override val kind: FailureKind get() = MqttFailureKinds.SessionDiscarded

        override fun toString(): String = "PublishFailure.SessionDiscarded"
    }

    /** The client ended for good, as [end] says, before the publish got its answer. */
    public class Closed(
        override val end: End<*>,
    ) : PublishFailure,
        Failure.Closed {
        override val kind: FailureKind get() = FailureKind.Ended

        override fun toString(): String = "PublishFailure.Closed($end)"
    }
}

/** Why a subscribe or unsubscribe did not happen. Each leaf is in exactly one of sans-io's three groups. */
public sealed interface SubscribeFailure {
    /** The server refused the filter with [reason] (3.1.1's 0x80 reads as 5.0's `UnspecifiedError`). */
    public class Refused(
        public val reason: ReasonCode,
    ) : SubscribeFailure,
        Failure.Rejected {
        override val kind: FailureKind get() = FailureKind.Refused

        override fun toString(): String = "SubscribeFailure.Refused($reason)"
    }

    /** The client ended for good, as [end] says, before the server answered. */
    public class Closed(
        override val end: End<*>,
    ) : SubscribeFailure,
        Failure.Closed {
        override val kind: FailureKind get() = FailureKind.Ended

        override fun toString(): String = "SubscribeFailure.Closed($end)"
    }
}

/** A message handler that did not finish: its QoS 1/2 message was acknowledged with a failure and is not redelivered. */
public sealed interface HandlerFailure {
    /** The topic the message was published to. */
    public val topic: String

    /** The handler threw: [failure] carries what. */
    public class Threw(
        override val topic: String,
        public val failure: HandlerFailed,
    ) : HandlerFailure {
        override fun toString(): String = "HandlerFailure.Threw($topic, $failure)"
    }

    /** The handler ran past its subscription's [bound] and was cancelled. */
    public class TimedOut(
        override val topic: String,
        public val bound: Duration,
    ) : HandlerFailure {
        override fun toString(): String = "HandlerFailure.TimedOut($topic, $bound)"
    }
}

/** MQTT's own failure kinds: sans-io's open set, past 0xFFFF under MQTT's prefix ("MQ"). */
public object MqttFailureKinds {
    private const val PREFIX = 0x4D51 shl 16

    /** [PublishFailure.SessionDiscarded]. */
    public val SessionDiscarded: FailureKind = FailureKind(PREFIX or 1)
}
