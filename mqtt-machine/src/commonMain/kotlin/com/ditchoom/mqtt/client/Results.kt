package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode

/*
 * The results of this module, each a closed list: the compiler checks that every case is handled, and none throws. They are the
 * end states of the handles (`PublishHandle.await()`), and the generated APIs return the same types. Every case has a public
 * factory (`PublishResult.acked(...)`), so an application can write a fake that returns one. The constructors are internal: a
 * factory is the one way to make a case, and a case has no `copy` or `componentN`.
 */

/** What the broker said in an acknowledgement of a PUBLISH that is a success. */
public sealed interface AckReason {
    /** 3.1.1: PUBACK and PUBREC carry no reason code. None is made up. */
    public object NoCode : AckReason {
        override fun toString(): String = "AckReason.NoCode"
    }

    /** 5.0: the reason code of the PUBACK or PUBREC: 0 (success) or 0x10 (no matching subscribers). */
    public class Given internal constructor(
        public val code: WireCode,
    ) : AckReason {
        override fun equals(other: Any?): Boolean = other is Given && other.code.wire == code.wire

        override fun hashCode(): Int = code.wire.hashCode()

        override fun toString(): String = "AckReason.Given(${code.name})"
    }

    public companion object {
        public fun given(code: WireCode): AckReason = Given(code)
    }
}

/**
 * How a QoS 1 or 2 publish ended, as far as the broker's first answer (QoS 2: PUBREC). A client that was given a store may also answer
 * [QueuedInStore]; one without a store answers [Settled], which has no such case, so a `when` over it needs none.
 */
public sealed interface PublishResult {
    /** What a client without a store answers: [Acked], [SentNoAck] and [Failed]. */
    public sealed interface Settled : PublishResult

    /** The ends without the broker's first answer: [Failed], [SentNoAck], [QueuedInStore]. What a handle that did not get one holds. */
    public sealed interface Unacked : PublishResult

    /** The broker has it: PUBACK (QoS 1) or PUBREC (QoS 2; PUBCOMP is [PublishHandle.awaitCompletion]). */
    public class Acked internal constructor(
        public val reason: AckReason,
    ) : Settled {
        override fun equals(other: Any?): Boolean = other is Acked && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "PublishResult.Acked($reason)"
    }

    /**
     * It was written, and no answer came: it may have arrived, so sending it again may duplicate it. This is not a failure: the message
     * may be where it should be.
     */
    public class SentNoAck internal constructor(
        public val why: Failure,
    ) : Settled,
        Unacked {
        override fun equals(other: Any?): Boolean = other is SentNoAck && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "PublishResult.SentNoAck($why)"
    }

    /**
     * The broker did not take it ([PublishRefused], 5.0 reason code 0x80 and above), or it never left ([why] says why): sending it again
     * cannot duplicate it.
     */
    public class Failed internal constructor(
        public val why: Failure,
    ) : Settled,
        Unacked {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "PublishResult.Failed($why)"
    }

    /**
     * This session did not send it, because of [why], and the store has it, or may have it: a later session sends it. Do not publish
     * it again, or it is delivered twice. [key] is the name the application gave it, to find it with [Mqtt.outgoing]. Only a client
     * that was given a store answers this.
     */
    public class QueuedInStore internal constructor(
        public val why: Failure,
        public val key: PublishKey,
    ) : PublishResult,
        Unacked {
        override fun equals(other: Any?): Boolean = other is QueuedInStore && other.why == why && other.key == key

        override fun hashCode(): Int = 31 * why.hashCode() + key.hashCode()

        override fun toString(): String = "PublishResult.QueuedInStore($why, $key)"
    }

    public companion object {
        public fun acked(reason: AckReason): Settled = Acked(reason)

        public fun sentNoAck(why: Failure): Settled = SentNoAck(why)

        public fun failed(why: Failure): Settled = Failed(why)

        public fun queuedInStore(
            why: Failure,
            key: PublishKey = PublishKey.None,
        ): PublishResult = QueuedInStore(why, key)
    }
}

/** How a QoS 2 publish ended after PUBREC: [Completed] at PUBCOMP, or [NotCompleted] when the session was lost before it. */
public sealed interface PublishCompletion {
    /** The broker's PUBCOMP: the exactly-once exchange is finished. */
    public object Completed : PublishCompletion {
        override fun toString(): String = "PublishCompletion.Completed"
    }

    /**
     * PUBREC was read and PUBCOMP did not come: the broker started a fresh session ([com.ditchoom.mqtt.client.SessionDiscarded]),
     * the client ended first, or its store stopped before it had noted the PUBREC ([StoreIsStopped]: the next run finishes the exchange). The broker had the message when it answered PUBREC; whether it was delivered once is not known.
     */
    public class NotCompleted internal constructor(
        public val why: Failure,
    ) : PublishCompletion {
        override fun equals(other: Any?): Boolean = other is NotCompleted && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "PublishCompletion.NotCompleted($why)"
    }

    public companion object {
        public fun notCompleted(why: Failure): PublishCompletion = NotCompleted(why)
    }
}

/** How a QoS 0 publish ended: nobody will confirm it. */
public sealed interface Qos0PublishResult {
    /** On its way: written to the link. */
    public object Sent : Qos0PublishResult {
        override fun toString(): String = "Qos0PublishResult.Sent"
    }

    /** It never left (no link was up: QoS 0 is never queued). */
    public class Failed internal constructor(
        public val why: Failure,
    ) : Qos0PublishResult {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Qos0PublishResult.Failed($why)"
    }

    public companion object {
        public fun failed(why: Failure): Qos0PublishResult = Failed(why)
    }
}

/** How a subscription ended its start: the block ran only for [Acked]. */
public sealed interface SubscribeResult<out R> {
    /** The broker said yes, granting [granted]; the block returned [value]. */
    public class Acked<out R> internal constructor(
        public val granted: QoS,
        public val value: R,
    ) : SubscribeResult<R> {
        override fun equals(other: Any?): Boolean = other is Acked<*> && other.granted == granted && other.value == value

        override fun hashCode(): Int = 31 * granted.hashCode() + (value?.hashCode() ?: 0)

        override fun toString(): String = "SubscribeResult.Acked($granted, $value)"
    }

    /** The broker said no. The block never ran. */
    public class Refused internal constructor(
        public val code: WireCode,
    ) : SubscribeResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is Refused && other.code.wire == code.wire

        override fun hashCode(): Int = code.wire.hashCode()

        override fun toString(): String = "SubscribeResult.Refused(${code.name})"
    }

    /**
     * The broker said yes, at [granted], which is below the [needed] the message type asks for. It was checked before the block ran;
     * the subscription was removed again (an UNSUBSCRIBE, or nothing sent when the session cannot hold it). The block never ran.
     */
    public class GrantedTooLow internal constructor(
        public val granted: QoS,
        public val needed: QoS,
    ) : SubscribeResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is GrantedTooLow && other.granted == granted && other.needed == needed

        override fun hashCode(): Int = 31 * granted.hashCode() + needed.hashCode()

        override fun toString(): String = "SubscribeResult.GrantedTooLow($granted, $needed)"
    }

    /** No answer from the broker: the block never ran. */
    public class NotSubscribed internal constructor(
        public val why: Failure,
    ) : SubscribeResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is NotSubscribed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "SubscribeResult.NotSubscribed($why)"
    }

    public companion object {
        public fun <R> acked(
            granted: QoS,
            value: R,
        ): SubscribeResult<R> = Acked(granted, value)

        public fun refused(code: WireCode): SubscribeResult<Nothing> = Refused(code)

        public fun grantedTooLow(
            granted: QoS,
            needed: QoS,
        ): SubscribeResult<Nothing> = GrantedTooLow(granted, needed)

        public fun notSubscribed(why: Failure): SubscribeResult<Nothing> = NotSubscribed(why)
    }
}

/** How a question over MQTT 5.0's request and response ended. */
public sealed interface RequestResult<out T> {
    /** The other side's response, in your own type. */
    public class Response<out T> internal constructor(
        public val value: T,
    ) : RequestResult<T> {
        override fun equals(other: Any?): Boolean = other is Response<*> && other.value == value

        override fun hashCode(): Int = value?.hashCode() ?: 0

        override fun toString(): String = "RequestResult.Response($value)"
    }

    /** The broker's reason for the question, and nothing else: MQTT has no "no" of the app's own. */
    public class Refused internal constructor(
        public val code: WireCode,
    ) : RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is Refused && other.code.wire == code.wire

        override fun hashCode(): Int = code.wire.hashCode()

        override fun toString(): String = "RequestResult.Refused(${code.name})"
    }

    /** The broker has the question and says nobody is subscribed to it (5.0 reason code 0x10). No response can come. */
    public object NoMatchingSubscribers : RequestResult<Nothing> {
        override fun toString(): String = "RequestResult.NoMatchingSubscribers"
    }

    /** The broker has the question and no response will come any more (the client ended, or the session was lost with it confirmed). */
    public class NoResponse internal constructor(
        public val why: Failure,
    ) : RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is NoResponse && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "RequestResult.NoResponse($why)"
    }

    /** It left, and the broker never confirmed it. */
    public class SentNoAck internal constructor(
        public val why: Failure,
    ) : RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is SentNoAck && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "RequestResult.SentNoAck($why)"
    }

    /** It never left: safe to ask again. */
    public class NotSent internal constructor(
        public val why: Failure,
    ) : RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is NotSent && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "RequestResult.NotSent($why)"
    }

    /**
     * A response came and does not decode. [bytes] is a copy in garbage-collected memory, so it may be kept: at most the capped
     * size, and [size] says the full size when it was cut. [toString] never prints the content.
     */
    public class Unreadable internal constructor(
        public val why: Failure,
        public val bytes: ReadBuffer,
        public val size: Int,
    ) : RequestResult<Nothing> {
        override fun toString(): String = "RequestResult.Unreadable($why, ${bytes.remaining()} of $size B)"
    }

    public companion object {
        public fun <T> response(value: T): RequestResult<T> = Response(value)

        public fun refused(code: WireCode): RequestResult<Nothing> = Refused(code)

        public val noMatchingSubscribers: RequestResult<Nothing> get() = NoMatchingSubscribers

        public fun noResponse(why: Failure): RequestResult<Nothing> = NoResponse(why)

        public fun sentNoAck(why: Failure): RequestResult<Nothing> = SentNoAck(why)

        public fun notSent(why: Failure): RequestResult<Nothing> = NotSent(why)

        public fun unreadable(
            why: Failure,
            bytes: ReadBuffer,
            size: Int,
        ): RequestResult<Nothing> = Unreadable(why, bytes, size)
    }
}

/** How a QoS 0 question ended: nothing confirms the question, so there is no broker answer to report. */
public sealed interface Qos0RequestResult<out T> {
    /** The other side's response. */
    public class Response<out T> internal constructor(
        public val value: T,
    ) : Qos0RequestResult<T> {
        override fun equals(other: Any?): Boolean = other is Response<*> && other.value == value

        override fun hashCode(): Int = value?.hashCode() ?: 0

        override fun toString(): String = "Qos0RequestResult.Response($value)"
    }

    /** It never left (no link was up). */
    public class NotSent internal constructor(
        public val why: Failure,
    ) : Qos0RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is NotSent && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Qos0RequestResult.NotSent($why)"
    }

    /** It left, and no response will come any more. */
    public class NoResponse internal constructor(
        public val why: Failure,
    ) : Qos0RequestResult<Nothing> {
        override fun equals(other: Any?): Boolean = other is NoResponse && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Qos0RequestResult.NoResponse($why)"
    }

    /** A response came and does not decode; see [RequestResult.Unreadable]. */
    public class Unreadable internal constructor(
        public val why: Failure,
        public val bytes: ReadBuffer,
        public val size: Int,
    ) : Qos0RequestResult<Nothing> {
        override fun toString(): String = "Qos0RequestResult.Unreadable($why, ${bytes.remaining()} of $size B)"
    }

    public companion object {
        public fun <T> response(value: T): Qos0RequestResult<T> = Response(value)

        public fun notSent(why: Failure): Qos0RequestResult<Nothing> = NotSent(why)

        public fun noResponse(why: Failure): Qos0RequestResult<Nothing> = NoResponse(why)

        public fun unreadable(
            why: Failure,
            bytes: ReadBuffer,
            size: Int,
        ): Qos0RequestResult<Nothing> = Unreadable(why, bytes, size)
    }
}
