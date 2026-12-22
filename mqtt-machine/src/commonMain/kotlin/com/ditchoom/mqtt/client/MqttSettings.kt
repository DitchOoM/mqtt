package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.PeerRuleTolerated
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Transport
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
 * - [connAckWithin]: how long CONNECT waits for CONNACK. [closeWithin]: how long [Mqtt.close] waits for the link to end.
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
    private val replay: ReplayKept,
) {
    public fun withLimits(limits: Limits): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, replay)

    public fun withReconnect(reconnect: Reconnect): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, replay)

    public fun withConnAckWithin(time: Duration): MqttSettings = MqttSettings(limits, reconnect, time, closeWithin, unmatched, peer, replay)

    public fun withCloseWithin(time: Duration): MqttSettings = MqttSettings(limits, reconnect, connAckWithin, time, unmatched, peer, replay)

    /**
     * Also lets [leaf] pass: `tolerate(LateDuplicateAck)`. Only a leaf marked [Tolerable] compiles; each one let through
     * is told to [observer] as a [PeerRuleTolerated].
     */
    public fun <T> tolerate(leaf: T): MqttSettings where T : Tolerable<MqttViolation>, T : Violation = withPeer(peer.tolerate(leaf))

    /** Also tells [observer] what the session did and each server rule let pass. */
    public fun withObserver(observer: Observer): MqttSettings = withPeer(peer.withObserver(observer))

    public fun withPeer(peer: PeerPolicy<MqttViolation>): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, replay)

    public fun withUnmatched(unmatched: Unmatched): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, replay)

    /**
     * These settings keeping every input of the client's session in [recorder], to replay it with [MqttProtocol] on the test kit: the
     * packets that arrive, the calls the app makes (a payload is kept whole), the room and the time of every turn, how each link ends and
     * which messages were given back when. The bytes are REAL, copied into the transport's memory and counted in [recorder]'s budget; nothing
     * is written or sent anywhere by itself. The user name, the password and 5.0's authentication data are never kept: `x` stands in
     * their place, as many as they are long, also in what is summed. Of the packets the client writes, [sent] keeps a checksum
     * ([SentBytes.Checksum], the default) or the bytes ([SentBytes.Keep]: a replay then says the first byte that differs). Off (the
     * default) a call does one check and nothing else.
     *
     * 3.1.1's close may make the broker forget with a second, short connection; that one is not recorded.
     *
     * ```
     * val recorder = Recorder(16.MiB, WhenFull.Stop)
     * @OptIn(RecordsRealBytes::class)
     * val settings = MqttSettings.Default.withReplay(recorder)
     * ```
     */
    @RecordsRealBytes
    public fun withReplay(
        recorder: Recorder<out Replayable>,
        sent: SentBytes = SentBytes.Checksum,
    ): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, ReplayKept.In(recorder, sent) { it.memory })

    /** As [withReplay], with the copies in [memory]: a test that counts the transport's. */
    internal fun withReplayIn(
        memory: BufferFactory,
        recorder: Recorder<out Replayable>,
        sent: SentBytes,
    ): MqttSettings = MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, ReplayKept.In(recorder, sent) { memory })

    internal fun withoutReplay(): MqttSettings =
        MqttSettings(limits, reconnect, connAckWithin, closeWithin, unmatched, peer, ReplayKept.Off)

    /** What a session over [on] keeps its inputs in. */
    @OptIn(RecordsRealBytes::class)
    internal fun replaying(on: Transport): Replaying =
        when (val kept = replay) {
            ReplayKept.Off -> Replaying.Off
            is ReplayKept.In -> Replaying.of(kept.recorder, on.clock, kept.memory(on), kept.sent)
        }

    private sealed interface ReplayKept {
        object Off : ReplayKept

        class In(
            val recorder: Recorder<out Replayable>,
            val sent: SentBytes,
            val memory: (Transport) -> BufferFactory,
        ) : ReplayKept
    }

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
                ReplayKept.Off,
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
 * [Rejected] answer (bad credentials, a refused client id: [ConnectRefused]), a protocol violation, and our own close.
 */
public object MqttReconnect {
    public val Retryable: ReconnectDecide = Reconnect.Exponential

    /** [Retryable] within the default budget (30 dials a minute). */
    public val Default: Reconnect = Reconnect.with(Retryable)
}
