package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.PeerRuleTolerated
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How a client runs, beside what it says in CONNECT. Built from [Default] with `with…` functions.
 *
 * - [limits]: the session's federal limits. `maxInFlightOps` bounds publishes and subscribes waiting for answers (at
 *   least 3: two places are kept for the client's own SUBSCRIBE-again and DISCONNECT); `maxHeldMessages` is the inbound
 *   window (5.0: the Receive Maximum announced, at most what CONNECT asks).
 * - [reconnect]: when to dial again after a link ends, within a budget of dials ([MqttReconnect.Default]).
 * - [connAckWithin]: how long CONNECT waits for CONNACK. [closeWithin]: how long [Mqtt.close] waits for the link to end,
 *   and with a store for the handlers that are at work.
 * - [unmatched]: what happens to a message no subscription matches.
 */
public class MqttSettings private constructor(
    public val limits: Limits,
    public val reconnect: Reconnect,
    public val connAckWithin: Duration,
    public val closeWithin: Duration,
    public val unmatched: Unmatched,
    /**
     * How this client treats the server: the rules it lets pass (none by default: strict) and the observer told of each
     * ([PeerRuleTolerated]) and of what the session did. The one slot every protocol's settings hold.
     */
    public val peer: PeerPolicy<MqttViolation>,
) {
    public fun withLimits(limits: Limits): MqttSettings = MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer)

    public fun withReconnect(reconnect: Reconnect): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer)

    public fun withConnAckWithin(time: Duration): MqttSettings = MqttSettings(limits, reconnect, time, closeWithin, unmatched, peer)

    public fun withCloseWithin(time: Duration): MqttSettings = MqttSettings(limits, reconnect, connAckWithin, time, unmatched, peer)

    /**
     * Also lets [leaf] pass: `tolerate(LateDuplicateAck)`. Only a leaf marked [Tolerable] compiles; each one let through
     * is told to [observer] as a [PeerRuleTolerated].
     */
    public fun <T> tolerate(leaf: T): MqttSettings where T : Tolerable<MqttViolation>, T : Violation = withPeer(peer.tolerate(leaf))

    /** Also tells [observer] what the session did and each server rule let pass. */
    public fun withObserver(observer: Observer): MqttSettings = withPeer(peer.withObserver(observer))

    public fun withPeer(peer: PeerPolicy<MqttViolation>): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer)

    public fun withUnmatched(unmatched: Unmatched): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer)

    override fun toString(): String = "MqttSettings($limits, $reconnect, connAck $connAckWithin, close $closeWithin, $unmatched)"

    public companion object {
        /** [Limits.Default], [MqttReconnect.Default], CONNACK within 15 s, close within 5 s, unmatched acknowledged and counted. */
        public val Default: MqttSettings =
            MqttSettings(
                Limits.Default,
                MqttReconnect.Default,
                15.seconds,
                5.seconds,
                Unmatched.AckAndCount,
                PeerPolicy.strict(),
            )
    }
}

/**
 * What happens to an inbound message no subscription matches (after a resumed session the server may deliver for
 * filters no subscription holds yet). Counted either way ([Mqtt.unmatched]).
 */
public sealed interface Unmatched {
    /** Acknowledged at once and counted. */
    public object AckAndCount : Unmatched {
        override fun toString(): String = "Unmatched.AckAndCount"
    }

    /** Given to [handler], off the session's lane; acknowledged once it returns, in arrival order, as any handler. */
    public class To(
        public val handler: UnmatchedHandler,
    ) : Unmatched {
        override fun toString(): String = "Unmatched.To($handler)"
    }
}

/** The catch-all for messages no subscription matches. [message] is lent: valid until this returns. */
public fun interface UnmatchedHandler {
    public suspend fun unmatched(message: MqttMessage)
}

/**
 * One subscription: [filter] at [qos]. Built with `with…` functions.
 *
 * - [handlerBound]: how long one message's handler may run ([HandlerBound.None]: no bound, the default; a stuck handler
 *   holds later acknowledgements only). Past the bound the handler is cancelled and the message acknowledged with a
 *   failure (5.0: 0x80; 3.1.1: a plain acknowledgement), reported as [HandlerFailure.TimedOut].
 * - [atMostOnceQueue]: how many QoS 0 messages wait for the handler; past it they are dropped and counted
 *   ([MqttSubscription.dropped]). QoS 1/2 messages are never dropped: the inbound window bounds them.
 */
public class MqttSubscribe private constructor(
    public val filter: TopicFilter,
    public val qos: QoS,
    public val handlerBound: HandlerBound,
    public val atMostOnceQueue: Int,
) {
    public constructor(
        filter: TopicFilter,
        qos: QoS,
    ) : this(filter, qos, HandlerBound.None, DEFAULT_QOS0_QUEUE)

    public fun withHandlerBound(bound: HandlerBound): MqttSubscribe = MqttSubscribe(filter, qos, bound, atMostOnceQueue)

    /**
     * @throws IllegalArgumentException when [messages] is below 1.
     */
    public fun withAtMostOnceQueue(messages: Int): MqttSubscribe {
        require(messages >= 1) { "the QoS 0 queue holds at least one message, not $messages" }
        return MqttSubscribe(filter, qos, handlerBound, messages)
    }

    override fun toString(): String = "MqttSubscribe($filter, $qos, $handlerBound, QoS 0 queue $atMostOnceQueue)"

    private companion object {
        const val DEFAULT_QOS0_QUEUE = 256
    }
}

/** How long a message handler may run. */
public sealed interface HandlerBound {
    /** No bound. */
    public object None : HandlerBound {
        override fun toString(): String = "HandlerBound.None"
    }

    /** At most [time]. */
    public class Within(
        public val time: Duration,
    ) : HandlerBound {
        override fun toString(): String = "HandlerBound.Within($time)"
    }
}

/**
 * MQTT's reconnect plan. [Retryable] is [Reconnect.Exponential]: it dials again, backing off, after a lost link, a missed
 * deadline, an overrun bound (3.1.1: the server redelivers), a server DISCONNECT, and a CONNACK refused for a reason that
 * may pass ([ConnectRefusedForNow]: server unavailable or busy, quota or connection rate exceeded); it gives up on any
 * answer whose kind does not pass (`kind.retry` is `NotAsIs`: bad credentials, a banned or refused client id: [ConnectRefused]), a protocol violation,
 * and our own close.
 */
public object MqttReconnect {
    public val Retryable: ReconnectDecide = Reconnect.Exponential

    /** [Retryable] within the default budget (30 dials a minute). */
    public val Default: Reconnect = Reconnect.with(Retryable)
}
