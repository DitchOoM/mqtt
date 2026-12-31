package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.WireCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlin.time.Duration

/**
 * Where an outgoing QoS 1 or 2 PUBLISH is: [Open] while the client still has work to do for it, [Ended] once it has none. The two
 * are different types, so a state that is over cannot be taken for one that is not.
 */
public sealed interface PublishState {
    /** Not finished: the client still has something to send or to hear for this message. */
    public sealed interface Open : PublishState {
        /** Waiting for a session or for room in the server's window. */
        public object Queued : Open {
            override fun toString(): String = "Open.Queued"
        }

        /** Handed to the session's writer. */
        public object Sending : Open {
            override fun toString(): String = "Open.Sending"
        }

        /** Written to the link for the first time. */
        public object Sent : Open {
            override fun toString(): String = "Open.Sent"
        }

        /**
         * QoS 2 only: the broker's PUBREC ("I have it"; the message will not be duplicated from here). PUBREL and PUBCOMP are still
         * to come, and the client does them alone, across reconnects. This is where [PublishResult.Acked] is answered.
         */
        public class Acked internal constructor(
            public val reason: AckReason,
        ) : Open {
            override fun toString(): String = "Open.Acked($reason)"
        }
    }

    /** Finished: the handle will not move again. */
    public sealed interface Ended : PublishState {
        /** QoS 1: the broker's PUBACK. */
        public class Acked internal constructor(
            public val reason: AckReason,
        ) : Ended {
            override fun toString(): String = "Ended.Acked($reason)"
        }

        /** QoS 2: the broker's PUBCOMP, after the PUBREC that carried [reason]. */
        public class Completed internal constructor(
            public val reason: AckReason,
        ) : Ended {
            override fun toString(): String = "Ended.Completed($reason)"
        }

        /** It was never acknowledged: it failed, it was sent without an answer, or the store holds it. [result] says which. */
        public class Failed internal constructor(
            public val result: PublishResult.Unacked,
        ) : Ended {
            override fun toString(): String = "Ended.Failed($result)"
        }

        /** QoS 2: PUBREC came (with [reason]), and PUBCOMP did not: [why]. */
        public class NotCompleted internal constructor(
            public val reason: AckReason,
            public val why: Failure,
        ) : Ended {
            override fun toString(): String = "Ended.NotCompleted($reason, $why)"
        }
    }
}

/** A QoS 1 or 2 publish; the QoS 0 publish has no handle, nobody confirms it. */
public enum class Confirmed(
    internal val qos: QoS,
) {
    AtLeastOnce(QoS.AtLeastOnce),
    ExactlyOnce(QoS.ExactlyOnce),
}

/**
 * A publish followed past its answer: [state] moves through the [PublishState]s, ending in an [PublishState.Ended]. [R] is what
 * [await] answers: [PublishResult.Settled] from a client without a store, [PublishResult] from one with a store.
 */
public class PublishHandle<out R : PublishResult> internal constructor(
    public val state: StateFlow<PublishState>,
    private val from: Retractable,
    private val generation: Long,
    private val shape: ResultShape<R>,
) {
    /**
     * Cancels the message: [Cancellation.Cancelled] when nothing of it was written, and this client will not write it. It then ends as
     * [PublishResult.Failed] with [PublishCancelled], and its place and its bytes go back; a client with a store says that once the
     * store has let go of the message, or [PublishResult.QueuedInStore] when it stops before. [Cancellation.TooLate] once the session began to write it, or when it is
     * over. Decided by one compare-and-set against the session's writer: exactly one of the two wins.
     */
    public fun cancel(): Cancellation = from.cancel(generation)

    /** The broker's first answer (QoS 1: PUBACK, QoS 2: PUBREC), or how it ended without one. Cancelling the wait leaves the publish alone. */
    public suspend fun await(): R =
        state
            .mapNotNull { s ->
                when (s) {
                    PublishState.Open.Queued, PublishState.Open.Sending, PublishState.Open.Sent -> null
                    is PublishState.Open.Acked -> PublishResult.acked(s.reason)
                    is PublishState.Ended.Acked -> PublishResult.acked(s.reason)
                    is PublishState.Ended.Completed -> PublishResult.acked(s.reason)
                    is PublishState.Ended.NotCompleted -> PublishResult.acked(s.reason)
                    is PublishState.Ended.Failed -> s.result
                }
            }.first()
            .let(shape::of)

    /**
     * How it ended after the broker's first answer: [PublishCompletion.Completed] at PUBCOMP (QoS 2) or at PUBACK (QoS 1, which has
     * no second answer), else [PublishCompletion.NotCompleted] with why not. A message that was never acknowledged did not
     * complete: [NotAcked] carries its [PublishResult].
     */
    public suspend fun awaitCompletion(): PublishCompletion =
        state
            .mapNotNull { s ->
                when (s) {
                    is PublishState.Open -> null
                    is PublishState.Ended.Acked -> PublishCompletion.Completed
                    is PublishState.Ended.Completed -> PublishCompletion.Completed
                    is PublishState.Ended.NotCompleted -> PublishCompletion.notCompleted(s.why)
                    is PublishState.Ended.Failed -> PublishCompletion.notCompleted(NotAcked(s.result))
                }
            }.first()

    override fun toString(): String = "PublishHandle(${state.value})"

    /** The same handle, answering as [to] says. */
    internal fun <S : PublishResult> shapedAs(to: ResultShape<S>): PublishHandle<S> = PublishHandle(state, from, generation, to)

    public companion object {
        /** A handle that ended as soon as it was made, as [PublishResult.Failed] for [why]: nothing was queued. */
        public fun failed(why: Failure): PublishHandle<PublishResult.Settled> =
            PublishHandle(
                MutableStateFlow(PublishState.Ended.Failed(PublishResult.Failed(why))),
                NothingToTakeBack,
                0,
                ResultShape.Unstored,
            )
    }
}

/**
 * How the core's answer, which may be [PublishResult.QueuedInStore], becomes what a client's type promises. A client given no store
 * never meets that case: [Unstored] says so when it is wrong, where it is wrong.
 */
internal sealed interface ResultShape<out R : PublishResult> {
    fun of(result: PublishResult): R

    data object Unstored : ResultShape<PublishResult.Settled> {
        override fun of(result: PublishResult): PublishResult.Settled =
            result as? PublishResult.Settled
                ?: throw IllegalStateException("a client given no store answered $result, which only a store can cause")
    }

    data object Stored : ResultShape<PublishResult> {
        override fun of(result: PublishResult): PublishResult = result
    }
}

/** The broker refused the PUBLISH with [code] (5.0 reason code 0x80 and above; 3.1.1 has no such answer). Sending it again cannot duplicate it. */
public class PublishRefused(
    public val code: WireCode,
) : MqttFailure {
    override val kind: FailureKind get() = code.refusalKind()

    override fun equals(other: Any?): Boolean = other is PublishRefused && other.code.wire == code.wire

    override fun hashCode(): Int = code.wire.hashCode()

    override fun toString(): String = "Failure/Mqtt/PublishRefused(code=${code.name})"
}

/** The message was never acknowledged by the broker, so it cannot have completed: [result] is how it ended. */
public class NotAcked(
    public val result: PublishResult.Unacked,
) : MqttFailure {
    override val kind: FailureKind get() = result.failureKind()

    override fun toString(): String = "Failure/Mqtt/NotAcked(result=$result)"
}

/** What [PublishHandle.cancel] did. */
public enum class Cancellation {
    /** Nothing of the message was written, and this client will not write it. */
    Cancelled,

    /** The session began to write it, or it was over: it was left as it was. */
    TooLate,
}

/** Who follows one use of a pooled publish through its [PublishState]s. Called on the lane, or by the caller that placed it or took it back. */
internal interface PublishTracker {
    fun moved(to: PublishState)
}

/** Asked once, just before a question is placed as use [generation] of [from]: false when it was given up, and it is not placed. */
internal fun interface PlacementClaim {
    fun placed(
        from: Retractable,
        generation: Long,
    ): Boolean
}

/** The tracker of a [PublishHandle]: shows the state. The first end stands: a message taken back keeps that reason, however the session ends. */
internal class ShownState(
    private val shown: MutableStateFlow<PublishState>,
) : PublishTracker {
    override fun moved(to: PublishState) {
        while (true) {
            val now = shown.value
            if (now is PublishState.Ended || shown.compareAndSet(now, to)) return
        }
    }
}

/** What a [PublishHandle] takes a message back from. */
internal interface Retractable {
    fun cancel(generation: Long): Cancellation
}

/** A QoS 0 publish while no link is up (before the first CONNACK, between links, or while the link is being replaced): QoS 0 is never queued. */
public object OfflineNow : MqttFailure {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun toString(): String = "Failure/Mqtt/OfflineNow"
}

/** A 5.0 message whose Message Expiry Interval ran out while it waited: it was dropped from the queue (§3.3.2.3.3). */
public object MessageExpired : MqttFailure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Mqtt/MessageExpired"
}

/** The caller took the message back with [PublishHandle.cancel]. */
public object PublishCancelled : MqttFailure {
    override val kind: FailureKind get() = FailureKind.stopped

    override fun toString(): String = "Failure/Mqtt/PublishCancelled"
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
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Mqtt/PublishQueueFull(limit=$limit, allowed=$allowed, held=$held, asked=$asked)"
}

/**
 * Every failure of this module, and the one sealed root of them: ask [kind] what to do, or `when` over the cases. The kind says whether
 * the same call may work later ([FailureKind.retry]); whether a message may have arrived is told by its [PublishResult], not by the kind.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface MqttFailure : Failure

/** What the core answers when the server refused a subscribe's filter; the public result is [SubscribeResult.Refused]. */
internal class SubscribeRefused(
    public val code: WireCode,
) : MqttFailure {
    override val kind: FailureKind get() = code.refusalKind()

    override fun toString(): String = "Failure/Mqtt/SubscribeRefused(code=${code.name})"
}

/**
 * A reader asked for [filter] with 5.0 subscription options other than the ones a reader already holds it with. The
 * server keeps one subscription per exact filter, so one set of options is all it can hold: nothing was sent, and the
 * reader that holds the filter keeps it as it was. Subscribe with the same options, or to another filter.
 */
public class FilterHeldWithOtherOptions(
    public val filter: TopicFilter,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/FilterHeldWithOtherOptions(filter=$filter)"
}

/**
 * The server's CONNACK said it takes no PUBLISH above [maximum] (5.0 Maximum QoS, §3.2.2.3.4), and this one asks for [requested].
 * Nothing was sent: a client that sends it is disconnected (0x9B), and one never lowers a QoS for the caller. Publish at or
 * below [maximum].
 */
public class QosAboveServerMaximum(
    public val requested: QoS,
    public val maximum: QoS,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/QosAboveServerMaximum(requested=$requested, maximum=$maximum)"
}

/**
 * The server's CONNACK said it keeps no retained messages (5.0 Retain Available 0, §3.2.2.3.5), and this PUBLISH asks it to.
 * Nothing was sent; the retain flag is never dropped for the caller. Publish without retain.
 */
public object RetainNotAvailable : MqttFailure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Mqtt/RetainNotAvailable"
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
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/PacketAboveServerMaximum(size=$size, maximum=$maximum, payloadRoom=$payloadRoom)"
}

/**
 * A value encoded for a publish needs more payload than the server's Maximum Packet Size [maximum] leaves room for ([payloadRoom] bytes
 * with this topic and QoS), so it was not sent; how large it would have been is not known: the encoding stopped growing at the room.
 * Shorten the value, or publish it in parts.
 */
public class EncodingAboveServerMaximum(
    public val maximum: Long,
    public val payloadRoom: Int,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/EncodingAboveServerMaximum(maximum=$maximum, payloadRoom=$payloadRoom)"
}

/**
 * The server's CONNACK said it takes topic aliases only up to [maximum] (5.0 Topic Alias Maximum, §3.2.2.3.8; 0 takes none),
 * and this PUBLISH carries [alias]. Nothing was sent. Publish with an alias of at most [maximum], or without one.
 */
public class TopicAliasAboveServerMaximum(
    public val alias: Int,
    public val maximum: Int,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/TopicAliasAboveServerMaximum(alias=$alias, maximum=$maximum)"
}

/**
 * The server's CONNACK said it takes no wildcard subscription (5.0 Wildcard Subscription Available 0, §3.2.2.3.11), and the
 * filter has one. Nothing was sent. Subscribe to exact topics.
 */
public object WildcardsNotAvailable : MqttFailure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Mqtt/WildcardsNotAvailable"
}

/**
 * The server's CONNACK said it takes no shared subscription (5.0 Shared Subscription Available 0, §3.2.2.3.13), and the
 * filter is one. Nothing was sent. Subscribe to the topic without `$share`.
 */
public object SharedSubscriptionsNotAvailable : MqttFailure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Mqtt/SharedSubscriptionsNotAvailable"
}

/**
 * This PUBLISH was sent on an earlier link and the session was kept (Session Present), so it is owed again (§4.4), but the new
 * link's server limits what a client may send: [because] says which, with the facts. Nothing was sent. The server may or may not
 * have received it before. Another connection could take it; publishing it again may work.
 */
public class PublishNotResent(
    public val because: MqttFailure,
) : MqttFailure {
    override val kind: FailureKind get() = because.kind

    override fun toString(): String = "Failure/Mqtt/PublishNotResent(because=$because)"
}

/**
 * The server refused CONNECT with [code] (a `ConnAckReason` on 5.0, a `ConnectReturnCode` on 3.1.1) for a reason that does
 * not pass: bad credentials, a refused client id, a banned client. The session does not dial again.
 */
public class ConnectRefused(
    public val code: WireCode,
) : MqttFailure {
    override val kind: FailureKind get() = code.refusalKind()

    override fun toString(): String = "Failure/Mqtt/ConnectRefused(code=${code.name})"
}

/**
 * It was sent, then the server started a fresh session (CONNACK without Session Present): the server forgot it, and it is
 * not sent again. It may or may not have been delivered. Publishing it again may work.
 */
public object SessionDiscarded : MqttFailure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = "Failure/Mqtt/SessionDiscarded"
}

/**
 * The session had no room for a call that held one of its [limit] places. The client counts its places so this does not
 * happen; the call was not sent and nothing changed, so the same call may work.
 */
public class SessionOverfull(
    public val limit: Int,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Mqtt/SessionOverfull(limit=$limit)"
}

/** The server refused CONNECT with [code] for a reason that may pass (server unavailable or busy, quota or rate exceeded): dial again. */
public class ConnectRefusedForNow(
    public val code: WireCode,
) : MqttFailure {
    override val kind: FailureKind get() = code.refusalKind()

    override fun toString(): String = "Failure/Mqtt/ConnectRefusedForNow(code=${code.name})"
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
