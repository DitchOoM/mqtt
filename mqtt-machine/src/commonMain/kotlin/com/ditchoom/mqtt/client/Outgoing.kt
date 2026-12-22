package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicName
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration.Companion.nanoseconds

/** Where a message in the outgoing list came from. */
public sealed interface Origin {
    /** Published by this run of the program. */
    public object ThisRun : Origin {
        override fun toString(): String = "Origin.ThisRun"
    }

    /** Recovered from before a restart. Nothing makes one until the store exists. */
    public object BeforeRestart : Origin {
        override fun toString(): String = "Origin.BeforeRestart"
    }
}

/** What an [OutgoingPublish] is now. */
public sealed interface OutgoingState {
    /** Still not finished, at [state]: queued, sending, written or (QoS 2) acknowledged at PUBREC. An end is not a state it can hold. */
    public class Open(
        public val state: PublishState.Open,
    ) : OutgoingState {
        override fun equals(other: Any?): Boolean = other is Open && other.state === state

        override fun hashCode(): Int = state.hashCode()

        override fun toString(): String = "OutgoingState.Open($state)"
    }

    /** Finished (answered, failed or taken back) since the list was made. The handle never shows another message. */
    public object Over : OutgoingState {
        override fun toString(): String = "OutgoingState.Over"
    }
}

/**
 * One QoS 1/2 publish that was not finished when [Mqtt.outgoing] looked: what it is, and a way to follow or take it back. The
 * facts are read once; [state] is live. The client reuses the memory behind a finished publish for the next one, and this handle
 * knows which use it names: it answers [OutgoingState.Over] (and [view] answers `gone`) rather than show another message.
 */
public class OutgoingPublish internal constructor(
    public val topic: TopicName,
    public val qos: QoS,
    /** The payload's size in bytes. */
    public val payloadSize: Int,
    /** When the publish was placed, on the clock the client was given. */
    public val since: Nanos,
    public val origin: Origin,
    private val op: ClientPublish,
    private val generation: Long,
) {
    /** Where it is now. Any thread; allocates only for the answer. */
    public val state: OutgoingState get() = op.outgoingState(generation)

    /** How long it has waited at [now] (the client's clock). */
    public fun waited(now: Nanos): kotlin.time.Duration = (now.raw - since.raw).coerceAtLeast(0).nanoseconds

    /**
     * Takes the message back as [PublishHandle.takeBack] does: [Retraction.TakenBack] when nothing of it was written, else
     * [Retraction.TooLate] (also when it is over).
     */
    public fun takeBack(): Retraction = op.takeBack(generation)

    /**
     * Runs [block] over a copy of the payload, in memory the block may keep. [gone] runs instead when the message finished before or
     * during the look (its result is then discarded). Copies only here: a list nobody reads costs nothing.
     */
    public fun <R> view(
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R = op.viewed(generation, payloadSize, gone, block)

    override fun toString(): String = "OutgoingPublish($topic, $qos, $payloadSize B, since $since, $origin)"
}
