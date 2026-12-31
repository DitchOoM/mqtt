package com.ditchoom.mqtt.client

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode

/** How far a caller of the core's publish waits: placed in the queue, written to the link (QoS 0), or the broker's first answer (PUBACK, PUBREC). */
internal enum class Until { Placed, Written, Answered }

/**
 * What the core's publish answers: a state reached ([Placed], [Written], [Acked]) or an end that is none of them ([Over]). The public
 * results are made from it at the edge ([Mqtt]); the shared instances make answering allocate nothing.
 */
internal sealed interface PublishAnswer {
    /** In the queue, nothing waited for. */
    object Placed : PublishAnswer

    /** Written to the link. */
    object Written : PublishAnswer

    /** The broker's first answer; [result] is the shared public result. */
    class Acked(
        val result: PublishResult.Acked,
    ) : PublishAnswer

    /** An end without the broker's first answer. Allocated when it happens: the rare path. */
    sealed interface Over : PublishAnswer {
        fun unacked(): PublishResult.Unacked

        /** The reason it ended, for a state that holds a [Failure]: a refusal has none of its own, it is [NotAcked]. */
        fun why(): Failure

        fun unsent(): Qos0PublishResult =
            throw IllegalStateException("a QoS 0 publish is never acknowledged, so it cannot be refused or unanswered")
    }

    /** It never left: nothing of it was written. */
    class NeverLeft(
        val why: Failure,
    ) : Over {
        override fun unacked(): PublishResult.Unacked = PublishResult.Failed(why)

        override fun why(): Failure = why

        override fun unsent(): Qos0PublishResult = Qos0PublishResult.Failed(why)
    }

    /** It was written and no answer came. */
    class MayHaveArrived(
        val why: Failure,
    ) : Over {
        override fun unacked(): PublishResult.Unacked = PublishResult.SentNoAck(why)

        override fun why(): Failure = why
    }

    /** It never left, and the store has it or may have it. */
    class InTheStore(
        val why: Failure,
        val key: PublishKey,
    ) : Over {
        override fun unacked(): PublishResult.Unacked = PublishResult.QueuedInStore(why, key)

        override fun why(): Failure = why
    }

    /** The broker said no. */
    class BrokerSaidNo(
        val code: WireCode,
    ) : Over {
        override fun unacked(): PublishResult.Unacked = PublishResult.Failed(PublishRefused(code))

        override fun why(): Failure = PublishRefused(code)
    }
}
