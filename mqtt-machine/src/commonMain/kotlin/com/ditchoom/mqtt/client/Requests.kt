package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.WireCode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/*
 * MQTT 5.0's request and response (§4.10): what a caller of `Mqtt5.request` follows, and what a responder answers with. 3.1.1 has no
 * Response Topic and no Correlation Data, so nothing here is reachable from `Mqtt`.
 */

/** Where a request is: [Open] until it is over, then [Ended] with its result, once. */
public sealed interface RequestState<out T> {
    /** Not over: the question is on its way, or its response is waited for. */
    public sealed interface Open : RequestState<Nothing> {
        /** Not handed to the session's writer yet: it waits for the reply topic's subscription, for a link, or for its turn. */
        public object Queued : Open {
            override fun toString(): String = "RequestState.Open.Queued"
        }

        /** Handed to the session's writer. */
        public object Sending : Open {
            override fun toString(): String = "RequestState.Open.Sending"
        }

        /** The question is written; the broker has not confirmed it (at QoS 0 it never does). */
        public object Written : Open {
            override fun toString(): String = "RequestState.Open.Written"
        }

        /** The broker has the question (PUBACK or PUBREC). Its response may come at any time, or never: nothing here gives up on it. */
        public class Acked internal constructor(
            public val reason: AckReason,
        ) : Open {
            override fun toString(): String = "RequestState.Open.Acked($reason)"
        }
    }

    /** Over: the handle will not move again. */
    public class Ended<out T> internal constructor(
        public val result: RequestResult<T>,
    ) : RequestState<T> {
        override fun toString(): String = "RequestState.Ended($result)"
    }
}

/** A request followed while it is open: see [Mqtt5.requestTracked]. */
public class RequestHandle<T> internal constructor(
    private val request: OpenRequest<T>,
) {
    public val state: StateFlow<RequestState<T>> get() = request.state

    /** How it ended. Cancelling this leaves the request alone. */
    public suspend fun await(): RequestResult<T> = request.await()

    /**
     * Takes the question back: [Retraction.TakenBack] when nothing of it was written (it ends as [RequestResult.NotSent] with
     * [PublishTakenBack]), [Retraction.TooLate] once the session began to write it, or when it is over.
     */
    public fun takeBack(): Retraction = request.takeBack()

    override fun toString(): String = "RequestHandle(${state.value})"

    public companion object {
        /** A handle that ended as soon as it was made, as [RequestResult.NotSent] for [why]: nothing was queued. */
        public fun <T> notSent(why: Failure): RequestHandle<T> {
            val request = OpenRequest<T>(0, QoS.AtLeastOnce, { error("never decoded") }, OpenRequests())
            request.end(RequestResult.notSent(why))
            return RequestHandle(request)
        }
    }
}

/** Where a reply topic came from that cannot be one. */
public enum class ReplyTopicSource {
    /** `clients/<client id>/replies`, with a client id that has a `+`, a `#` or another character no topic name has, or is too long. */
    ClientId,

    /** The server's Response Information, which is text of its own choosing. */
    ResponseInformation,

    /** The topic the application named: `$share/…` names a shared subscription, whose responses other clients would get. */
    Named,
}

/**
 * There is no topic responses can come to: the one made from [from] is not a topic name, or it would subscribe to a shared
 * subscription. Nothing was sent. Name one with [com.ditchoom.mqtt.v5.Mqtt5Connect.withReplyTopic]. The text itself is not repeated here.
 */
public class NoReplyTopic(
    public val from: ReplyTopicSource,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/Mqtt/NoReplyTopic(from=$from)"
}

/** The server refused the subscription to the reply topic with [code], so no response could come. The next request asks for it again. */
public class ReplyTopicRefused(
    public val code: WireCode,
) : MqttFailure {
    override val kind: FailureKind get() = code.refusalKind()

    override fun toString(): String = "Failure/Mqtt/ReplyTopicRefused(code=${code.name})"
}

/** What a received message asks for: see [Mqtt5.requestOf]. */
public sealed interface ReceivedRequest {
    /** The message has no Response Topic (§3.3.2.3.5): it is not a request, and there is nowhere to respond to. */
    public object NoResponseTopic : ReceivedRequest {
        override fun toString(): String = "ReceivedRequest.NoResponseTopic"
    }

    /**
     * A request that can be responded to, once. It holds its own copy of the Response Topic and the Correlation Data, so it may be kept
     * and answered after the handler that received the message returned. The requester may be gone by then: the server may say so
     * (reason 0x10 in [RespondResult.Acked]), and nothing else tells. A request delivered twice (QoS 1) is two of these, and the
     * requester takes the first response only.
     */
    public class Answerable internal constructor(
        private val responder: Responder,
    ) : ReceivedRequest {
        /**
         * Publishes [payload] (copied, as [Mqtt.publish] does) to the Response Topic with the request's Correlation Data. Cancelled before the
         * response is in the queue, nothing is sent and the request may be responded to again; after that, the response goes on and is the answer.
         */
        public suspend fun respond(
            payload: ReadBuffer,
            qos: Confirmed,
        ): RespondResult = responder.respond(payload, qos)

        /** As [respond], at QoS 0. */
        public suspend fun respondAtMostOnce(payload: ReadBuffer): Qos0RespondResult = responder.respondAtMostOnce(payload)

        override fun toString(): String = "ReceivedRequest.Answerable($responder)"
    }
}

/** How a QoS 1 or 2 response ended. Only [NotSent] leaves the request unanswered: after every other case it takes no second response. */
public sealed interface RespondResult {
    /** The broker has the response. [reason] says when the broker told that nobody is subscribed to it: the requester is gone. */
    public class Acked internal constructor(
        public val reason: AckReason,
    ) : RespondResult {
        override fun equals(other: Any?): Boolean = other is Acked && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "RespondResult.Acked($reason)"
    }

    /** The broker said no. */
    public class Refused internal constructor(
        public val code: WireCode,
    ) : RespondResult {
        override fun equals(other: Any?): Boolean = other is Refused && other.code.wire == code.wire

        override fun hashCode(): Int = code.wire.hashCode()

        override fun toString(): String = "RespondResult.Refused(${code.name})"
    }

    /** It was written, and no answer came: it may have arrived. It is not sent again. */
    public class SentNoAck internal constructor(
        public val why: Failure,
    ) : RespondResult {
        override fun equals(other: Any?): Boolean = other is SentNoAck && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "RespondResult.SentNoAck($why)"
    }

    /** It never left: the request is still unanswered, and may be responded to again. */
    public class NotSent internal constructor(
        public val why: Failure,
    ) : RespondResult {
        override fun equals(other: Any?): Boolean = other is NotSent && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "RespondResult.NotSent($why)"
    }

    /**
     * This request has its response, or another call is giving it now. Nothing was sent for this call. If that other response is never sent
     * (it ends [NotSent], its caller left before it had a place in the queue, or it was taken back), the request may be responded to again.
     */
    public object AlreadyAnswered : RespondResult {
        override fun toString(): String = "RespondResult.AlreadyAnswered"
    }

    public companion object {
        public fun acked(reason: AckReason): RespondResult = Acked(reason)

        public fun refused(code: WireCode): RespondResult = Refused(code)

        public fun sentNoAck(why: Failure): RespondResult = SentNoAck(why)

        public fun notSent(why: Failure): RespondResult = NotSent(why)

        public val alreadyAnswered: RespondResult get() = AlreadyAnswered
    }
}

/** How a QoS 0 response ended. Only [NotSent] leaves the request unanswered. */
public sealed interface Qos0RespondResult {
    /** Written to the link; nobody confirms it. */
    public object Sent : Qos0RespondResult {
        override fun toString(): String = "Qos0RespondResult.Sent"
    }

    /** It never left: the request is still unanswered, and may be responded to again. */
    public class NotSent internal constructor(
        public val why: Failure,
    ) : Qos0RespondResult {
        override fun equals(other: Any?): Boolean = other is NotSent && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Qos0RespondResult.NotSent($why)"
    }

    /** As [RespondResult.AlreadyAnswered]. */
    public object AlreadyAnswered : Qos0RespondResult {
        override fun toString(): String = "Qos0RespondResult.AlreadyAnswered"
    }

    public companion object {
        public fun notSent(why: Failure): Qos0RespondResult = NotSent(why)
    }
}

/** The end of [this] request. */
internal suspend fun <T> OpenRequest<T>.await(): RequestResult<T> =
    (
        state.first {
            it is RequestState.Ended
        } as RequestState.Ended<T>
    ).result
