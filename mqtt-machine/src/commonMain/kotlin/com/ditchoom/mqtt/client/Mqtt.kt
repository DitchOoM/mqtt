package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.Publish311
import com.ditchoom.mqtt.connection.Publish5
import com.ditchoom.mqtt.connection.PublishBody
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.SessionAtServer
import com.ditchoom.mqtt.connection.StateLives
import com.ditchoom.mqtt.connection.Subscribe311
import com.ditchoom.mqtt.connection.Subscribe5
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.mqtt.connection.Unsubscribe311
import com.ditchoom.mqtt.connection.Unsubscribe5
import com.ditchoom.mqtt.connection.Wire311
import com.ditchoom.mqtt.connection.Wire5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Subscription
import com.ditchoom.mqtt.v311.Mqtt311Will
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Subscription
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.SubscribeProperties
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.mqtt.v5.properties5
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * An MQTT client: one session (one client id at one broker) over any sans-io [Transport] (TCP, TLS, WebSocket, QUIC
 * stream…), reconnecting by its settings' plan. [Mqtt] speaks 3.1.1; [Mqtt5] speaks 5.0 and is an [Mqtt]. It belongs to
 * the [ConnectionScope] it was opened on ([connectMqtt], [connectMqtt5]) and ends with it: on a graceful end it says
 * DISCONNECT (MQTT 3.1.1 and 5.0 §3.14) and waits, within the end's limit; on an immediate one it cuts the link. The link is
 * not a type to hold: it is a [state] of this client (`Live`, `Waiting` while the plan redials, `Closed`), and a dropped
 * link keeps the client, its subscriptions and its queued publishes.
 *
 * ```
 * connectionScope {
 *     val mqtt = connectMqtt(transport, Mqtt311Connect("sensor-7")).orReturn { return it }   // answers at once; dials in the background
 *     mqtt.publish("sensors/7/temp", reading, QoS.AtLeastOnce)  // suspends to Acked
 *     val sub = mqtt.subscribe("sensors/+/temp", QoS.AtLeastOnce).fold({ it }, { return })
 *     sub.readEach { show(it.payload) }                      // PUBACK leaves after the block, in arrival order
 * }                                                          // DISCONNECT, then the link closes
 * ```
 *
 * Every call is safe from any thread, the main thread included: nothing blocks.
 */
public abstract class Mqtt<out R : PublishResult> internal constructor() {
    internal abstract val core: ClientCore<*, *>

    internal abstract val shape: ResultShape<R>

    /** The session's life: Idle, Connecting, Live, Waiting (to dial again), Closing, Closed. */
    public val state: StateFlow<SessionState> get() = core.states.state

    /**
     * Whether a link is accepted, and what the broker holds of the session when it came up ([BrokerSession.Kept] or
     * [BrokerSession.Fresh]: Session Present). A subscription never reports missed messages; a lost session shows here.
     */
    public abstract val connection: StateFlow<MqttConnection>

    /**
     * The QoS 1/2 publishes that are not finished, each as it was when read: topic, QoS, payload size, since when it waits (the
     * client's clock), live state, whether it came from before a restart, a copy of its content in [OutgoingPublish.view] and
     * [OutgoingPublish.cancel]. QoS 0 is never in it. A snapshot: safe from any thread while the session runs, with no lock on
     * its lane; a client nobody asks costs nothing per publish. A use that finished while the list was made is left out.
     */
    public fun outgoing(): List<OutgoingPublish> = core.outgoing()

    /** Those of [outgoing] that were published with [key], in this run or an earlier one; [OutgoingPublish.since] says which came first. */
    public fun outgoing(key: MessageKey): List<OutgoingPublish> = core.outgoing().filter { it.key == key }

    /** How many publishes [outgoing] would list, readable at any time without building the list. */
    public val outgoingCount: Int get() = core.outgoingCount()

    /** The bytes (whole PUBLISH packets) of the publishes [outgoing] would list, readable at any time without building the list. */
    public val outgoingBytes: Long get() = core.outgoingBytes()

    /** What the store keeps of the session, to look at and to drop: subscriptions, unread messages, how full it is. Empty without a store. */
    public val kept: KeptSession get() = core.keptSession

    /** Handlers that threw or ran past their bound: each such message was acknowledged with a failure, not redelivered. */
    public val handlerFailures: SharedFlow<HandlerFailure> get() = core.failures.asSharedFlow()

    /** Inbound messages no subscription matched. */
    public val unmatched: Long get() = core.unmatchedCount.load()

    /** Runs the session until it ends: dial, pump, reconnect by the plan, until [close] or the plan gives up. Once, by the owner that opened this. */
    internal abstract suspend fun run(): SessionClosed

    /**
     * Publishes [payload] (position to limit; copied once into the client's own memory when the publish is placed: it may be
     * reused or freed as soon as this returns or suspends, and the position is not moved) and waits for the broker's first answer:
     * PUBACK (QoS 1) or PUBREC (QoS 2: the broker has it; the client finishes PUBREL and PUBCOMP alone, across reconnects, and a
     * handle from [publishTracked] ends at PUBCOMP). While offline the message is queued and sent when a link is up, also when this
     * call is cancelled: cancelling stops the wait, not the message. [key] is the application's name for it, to find it in [outgoing].
     */
    public suspend fun publish(
        topic: TopicName,
        payload: ReadBuffer,
        qos: Confirmed,
        retain: Retain = Retain.NotRetained,
        key: PublishKey = PublishKey.None,
    ): R = shape.of(core.publish(topic, payload, qos.qos, retain, Until.Answered, key = key).confirmed())

    /** A QoS 0 publish: [Qos0PublishResult.Sent] once written to the link; while no link is up it is [Qos0PublishResult.Failed] at once, never queued. */
    public suspend fun publishAtMostOnce(
        topic: TopicName,
        payload: ReadBuffer,
        retain: Retain = Retain.NotRetained,
    ): Qos0PublishResult = core.publish(topic, payload, QoS.AtMostOnce, retain, Until.Written).unconfirmed()

    /**
     * As [publish], where the client encodes [value] with [codec] straight into the memory of the message (its own buffer factory, given back
     * when the message is done, and also when [codec] throws or the publish is [PublishResult.Failed]): no buffer of the caller's to free.
     * A codec that throws is [PublishResult.Failed] with [EncodingFailed]; nothing was sent. An exact [com.ditchoom.buffer.codec.WireSize]
     * is allocated once; otherwise the message starts at its likely size and doubles, from the same factory, until the value fits (the codec
     * runs again, as buffer's own `encodeToPlatformBuffer` does), up to the server's Maximum Packet Size: above it the answer is
     * [PublishResult.Failed] with [PacketAboveServerMaximum] and nothing is queued.
     */
    public suspend fun <T> publish(
        topic: TopicName,
        value: T,
        codec: Encoder<T>,
        qos: Confirmed,
        retain: Retain = Retain.NotRetained,
        key: PublishKey = PublishKey.None,
    ): R = shape.of(encoded(topic, value, codec, qos.qos, retain, Until.Answered, key).confirmed())

    /** As [publishAtMostOnce], encoding as [publish] above does. */
    public suspend fun <T> publishAtMostOnce(
        topic: TopicName,
        value: T,
        codec: Encoder<T>,
        retain: Retain = Retain.NotRetained,
    ): Qos0PublishResult = encoded(topic, value, codec, QoS.AtMostOnce, retain, Until.Written, PublishKey.None).unconfirmed()

    private suspend inline fun <T> encoded(
        topic: TopicName,
        value: T,
        codec: Encoder<T>,
        qos: QoS,
        retain: Retain,
        until: Until,
        key: PublishKey,
    ): PublishAnswer =
        growing(core, topic, qos, value, codec, { why -> PublishAnswer.NeverLeft(why) }) { capacity ->
            core.publishEncoding(topic, qos, retain, until, capacity, value, codec, key = key)
        }

    /** As [publishTracked], encoding [value] with [codec] as [publish] does (the handle ends as [PublishResult.Failed] when it cannot be). */
    public suspend fun <T> publishTracked(
        topic: TopicName,
        value: T,
        codec: Encoder<T>,
        qos: Confirmed,
        retain: Retain = Retain.NotRetained,
        key: PublishKey = PublishKey.None,
    ): PublishHandle<R> =
        growing(core, topic, qos.qos, value, codec, { why -> core.refusedHandle(PublishAnswer.NeverLeft(why)) }) { capacity ->
            core.publishTrackedEncoding(topic, qos.qos, retain, capacity, value, codec, key = key)
        }.shapedAs(shape)

    /** Publishes and answers once placed, with a handle whose state follows it to its end. */
    public suspend fun publishTracked(
        topic: TopicName,
        payload: ReadBuffer,
        qos: Confirmed,
        retain: Retain = Retain.NotRetained,
        key: PublishKey = PublishKey.None,
    ): PublishHandle<R> = core.publishTracked(topic, payload, qos.qos, retain, key = key).shapedAs(shape)

    /**
     * As [publish], where the caller writes the payload itself, straight into the queue's own memory for the message (room for
     * [capacity] bytes): no second copy. Internal: the generated API uses it.
     */
    internal suspend fun publishWriting(
        topic: TopicName,
        qos: QoS,
        retain: Retain,
        until: Until,
        capacity: Int,
        write: (WriteBuffer) -> Unit,
    ): PublishAnswer = core.publishWriting(topic, qos, retain, until, capacity, write = write)

    /**
     * Subscribes to [filter] at [qos] and runs [block] over the subscription once the broker granted it, at least [atLeast]. Leaving
     * [block] (returning, throwing or cancelling) unsubscribes, also in a client with a store: the broker queues for this filter while the
     * application is away only if the client was closed, or the process ended, while [block] still ran. [SubscribeResult.GrantedTooLow] is decided before [block] runs, and
     * the filter is unsubscribed again then; [SubscribeResult.Refused] and [SubscribeResult.NotSubscribed] never run it either.
     * [MqttSubscription.granted] is readable inside the block.
     */
    public suspend fun <R> subscribe(
        filter: TopicFilter,
        qos: QoS,
        atLeast: QoS = QoS.AtMostOnce,
        block: suspend MqttSubscription.() -> R,
    ): SubscribeResult<R> = subscribe(MqttSubscribe(filter, qos), atLeast, block)

    /** As above, as [request] says. */
    public suspend fun <R> subscribe(
        request: MqttSubscribe,
        atLeast: QoS = QoS.AtMostOnce,
        block: suspend MqttSubscription.() -> R,
    ): SubscribeResult<R> = core.subscribe(request).during(atLeast, block)

    /**
     * How far handlers are behind: [none] when every delivered QoS 1/2 message is acknowledged, else [behind] with how
     * many are not and since when (the transport's clock) the oldest waits. Any thread; allocates nothing.
     */
    public inline fun <R> delivery(
        none: () -> R,
        behind: (unretired: Int, oldestSince: Nanos) -> R,
    ): R {
        while (true) {
            val v = lagVersion()
            if (v and 1L != 0L) continue
            val count = lagCount()
            val since = lagSince()
            if (lagVersion() != v) continue
            return if (count == 0L) none() else behind(count.toInt(), Nanos(since))
        }
    }

    @PublishedApi internal fun lagVersion(): Long = core.machines.places.lagVersionNow()

    @PublishedApi internal fun lagCount(): Long = core.machines.places.lagCountNow()

    @PublishedApi internal fun lagSince(): Long = core.machines.places.lagSinceNow()

    /**
     * Ends this one client early, without ending its owner: a graceful end that does not wait. DISCONNECT, then no reconnect;
     * the link is aborted if it is still up after the settings' `closeWithin` (the owner's graceful end uses the nearer of that and
     * its own limit, and waits). With a store ([MqttStore]) DISCONNECT waits for handlers that are at work, at most half of that time, and
     * no other message is handed over. The client then leaves the owner; watch [state] for `Closed`. There is no immediate form: cut a
     * client with the owner's `shutdown(Shutdown.Immediate)`, or cancel the block form.
     */
    public fun close(): Unit = core.close()

    /**
     * Leaves for good, as an app does when its user logs out: the session ends here and at the broker, and the client closes. With a store
     * ([MqttStore.Kept]) [close] only means "away": the session goes on in the store, and the broker keeps queueing for it. This is the
     * other way. In this order, so that a crash at any moment leaves the whole session in the store or none of it: the store forgets the
     * session (its subscriptions, the received messages nobody handled, the unsent publishes) in one record; once that is durable the
     * publishes that are not finished end as [SessionEnded], and the broker is told, on 5.0 by DISCONNECT with Session Expiry Interval 0
     * (§3.14.2.2.2, always allowed), on 3.1.1, which has no such field, by a short second connection with the same client id and
     * Clean Session = 1 ([MQTT-3.1.2-6]) that says DISCONNECT. Neither version answers a DISCONNECT: [ForgetOutcome.Forgotten] is "told".
     *
     * Offline, or when the broker cannot be told within [within], the store is still emptied and the answer is [SessionEnd.Ended] with
     * [ForgetOutcome.MayRemain]: the broker may keep the session, and queue for it, until it expires it. Nothing is retried in the
     * background; a client with this client id and an empty store ends what is left of it when it connects.
     *
     * The first call does it, a second one is answered what the first was, one after [close] is [SessionEnd.AlreadyClosed]; [close] after it
     * changes nothing. Without a store it is [close] that makes the broker forget the session whatever the settings asked for. It does not
     * stop when its caller is cancelled: half an end would be neither a kept session nor a gone one.
     */
    public suspend fun endSession(within: Duration): SessionEnd = core.endSession(within)

    /** As [endSession], within the settings' `closeWithin`. */
    public suspend fun endSession(): SessionEnd = core.endSession(core.settings.closeWithin)
}

/** An MQTT 3.1.1 client over [transport], connecting as [connect]: not yet running; [connectMqtt] runs it on an owner. */
internal fun <R : PublishResult> Mqtt(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings,
    shape: ResultShape<R>,
    drains: DrainStart = ObserverDrains,
    records: Records = Records.None,
): Mqtt<R> = Mqtt311Client(Core311(transport, connect, settings, drains, records), shape)

/** As above, answering as [records] says: without a store [PublishResult.Settled], else [PublishResult]. */
internal fun Mqtt(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings,
    drains: DrainStart = ObserverDrains,
    records: Records = Records.None,
): Mqtt<PublishResult> =
    Mqtt311Client(
        Core311(transport, connect, settings, drains, records),
        if (records ===
            Records.None
        ) {
            ResultShape.Unstored
        } else {
            ResultShape.Stored
        },
    )

/** An MQTT 3.1.1 client over [transport], connecting as [connect], with [MqttSettings.Default]. */
internal fun Mqtt(
    transport: Transport,
    connect: Mqtt311Connect,
): Mqtt<PublishResult> = Mqtt(transport, connect, MqttSettings.Default)

private class Mqtt311Client<out R : PublishResult>(
    override val core: Core311,
    override val shape: ResultShape<R>,
) : Mqtt<R>() {
    override val connection: StateFlow<MqttConnection> get() = core.connection

    override suspend fun run(): SessionClosed = core.run()

    override fun toString(): String = "Mqtt(3.1.1, ${state.value})"
}

/**
 * An MQTT 5.0 client. A server DISCONNECT ends the link as [com.ditchoom.outcome.End.PeerClosed] with 5.0's reason code; publishes may carry [PublishProperties]. The Receive Maximum
 * announced is the smaller of CONNECT's and the settings' `maxHeldMessages`.
 */
public class Mqtt5<out R : PublishResult> internal constructor(
    override val core: Core5,
    override val shape: ResultShape<R>,
) : Mqtt<R>() {
    /** As [Mqtt.connection], with 5.0's session expiry on a link that is up. */
    override val connection: StateFlow<Mqtt5Connection> get() = core.connection

    override suspend fun run(): SessionClosed = core.run()

    /**
     * As [Mqtt.subscribe], with 5.0 subscription [options] (No Local, Retain As Published, Retain Handling). The server holds one
     * subscription per exact filter, so readers of one filter must ask for the same options: a second reader asking for others is
     * [SubscribeResult.NotSubscribed] with [FilterHeldWithOtherOptions]. [options]' maximum QoS is [request]'s own.
     */
    public suspend fun <R> subscribe(
        request: MqttSubscribe,
        options: SubscriptionOptions,
        atLeast: QoS = QoS.AtMostOnce,
        block: suspend MqttSubscription.() -> R,
    ): SubscribeResult<R> = core.subscribe(request, options.withMaximumQoS(QoS.AtMostOnce).raw).during(atLeast, block)

    /** As [Mqtt.publish], carrying [properties]. */
    public suspend fun publish(
        topic: TopicName,
        payload: ReadBuffer,
        qos: Confirmed,
        retain: Retain,
        properties: PublishProperties,
        key: PublishKey = PublishKey.None,
    ): R = shape.of(core.publish(topic, payload, qos.qos, retain, Until.Answered, properties, key).confirmed())

    /** As [Mqtt.publishAtMostOnce], carrying [properties]. */
    public suspend fun publishAtMostOnce(
        topic: TopicName,
        payload: ReadBuffer,
        retain: Retain,
        properties: PublishProperties,
    ): Qos0PublishResult = core.publish(topic, payload, QoS.AtMostOnce, retain, Until.Written, properties).unconfirmed()

    /**
     * Asks a question (§4.10) and waits for its response: publishes [payload] to [topic] with this client's reply topic as Response Topic
     * and a Correlation Data of its own, and answers with the response, turned into a [T] by [decode] (which reads the received bytes, does
     * not keep them, and throws when they are not a [T]). The first request subscribes to the reply topic
     * ([com.ditchoom.mqtt.v5.ReplyTopic]) and waits for the server's yes; the subscription stays until the client ends.
     *
     * There is no timeout: use `withTimeout`. Cancelling ends the wait, and a response that comes later is counted in [strayResponses]. The
     * question, once queued, is still sent, as any publish is. [RequestResult] has the ways it ends without a response.
     */
    public suspend fun <T> request(
        topic: TopicName,
        payload: ReadBuffer,
        qos: Confirmed,
        decode: (ReadBuffer) -> T,
    ): RequestResult<T> = core.requests.request(topic, payload, qos.qos, decode)

    /** As [request], with the question at QoS 0: while no link is up it is [Qos0RequestResult.NotSent] at once. */
    public suspend fun <T> requestAtMostOnce(
        topic: TopicName,
        payload: ReadBuffer,
        decode: (ReadBuffer) -> T,
    ): Qos0RequestResult<T> {
        if (!core.machines.online()) return Qos0RequestResult.notSent(OfflineNow)
        return core.requests.request(topic, payload, QoS.AtMostOnce, decode).unconfirmed()
    }

    /**
     * As [request], answering at once with a handle whose state follows the question and its response. [payload] is copied before this
     * returns. The request stays open until it ends or is taken back: nobody waiting on the handle does not end it.
     */
    public fun <T> requestTracked(
        topic: TopicName,
        payload: ReadBuffer,
        qos: Confirmed,
        decode: (ReadBuffer) -> T,
    ): RequestHandle<T> = core.requests.tracked(topic, payload, qos.qos, decode)

    /**
     * As [request], where the question is [question] encoded with [codec] straight into the queue's own memory (see [Mqtt.publish] with a
     * codec: the same growth up to the server's Maximum Packet Size, the same [EncodingFailed], nothing left behind).
     */
    public suspend fun <Q, T> request(
        topic: TopicName,
        question: Q,
        codec: Encoder<Q>,
        qos: Confirmed,
        decode: (ReadBuffer) -> T,
    ): RequestResult<T> =
        growing(core, topic, qos.qos, question, codec, { why -> RequestResult.notSent(why) }) { capacity ->
            core.requests.request(topic, core.draftEncoding(capacity, question, codec), qos.qos, decode)
        }

    /** As [requestAtMostOnce], encoding the question as [request] above does. */
    public suspend fun <Q, T> requestAtMostOnce(
        topic: TopicName,
        question: Q,
        codec: Encoder<Q>,
        decode: (ReadBuffer) -> T,
    ): Qos0RequestResult<T> {
        if (!core.machines.online()) return Qos0RequestResult.notSent(OfflineNow)
        return growing(core, topic, QoS.AtMostOnce, question, codec, { why -> RequestResult.notSent(why) }) { capacity ->
            core.requests.request(topic, core.draftEncoding(capacity, question, codec), QoS.AtMostOnce, decode)
        }.unconfirmed()
    }

    /** As [requestTracked], encoding the question as [request] above does. */
    public fun <Q, T> requestTracked(
        topic: TopicName,
        question: Q,
        codec: Encoder<Q>,
        qos: Confirmed,
        decode: (ReadBuffer) -> T,
    ): RequestHandle<T> =
        growing(core, topic, qos.qos, question, codec, { why -> RequestHandle.notSent<T>(why) }) { capacity ->
            core.requests.tracked(topic, core.draftEncoding(capacity, question, codec), qos.qos, decode)
        }

    /** Messages on the reply topic that no open request asked for: late, repeated, or not for this client. Each was acknowledged and ignored. */
    public val strayResponses: Long get() = core.requests.stray.load()

    /** Whether [message], received by this client and lent to its handler now, asks for a response, and the way to give it. */
    public fun requestOf(message: MqttMessage): ReceivedRequest {
        val topic = message.properties5.responseTopic
        if (topic !is TextProperty.Present) return ReceivedRequest.NoResponseTopic
        val to = TopicName.parse(topic.text).fold({ it }, { return ReceivedRequest.NoResponseTopic })
        val correlation = message.properties5.correlationData({ BinaryProperty.Absent }, { BinaryProperty.Present(managedCopy(it)) })
        return ReceivedRequest.Answerable(Responder(core, to, correlation))
    }

    override fun toString(): String = "Mqtt5(${state.value})"
}

/** An MQTT 5.0 client over [transport], connecting as [connect]: not yet running; [connectMqtt5] runs it on an owner. */
internal fun <R : PublishResult> Mqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings,
    shape: ResultShape<R>,
    drains: DrainStart = ObserverDrains,
    correlation: Long = correlationPrefix(),
    records: Records = Records.None,
): Mqtt5<R> = Mqtt5(Core5(transport, connect, settings, drains, correlation, records), shape)

/** As above, answering as [records] says: without a store [PublishResult.Settled], else [PublishResult]. */
internal fun Mqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings,
    drains: DrainStart = ObserverDrains,
    correlation: Long = correlationPrefix(),
    records: Records = Records.None,
): Mqtt5<PublishResult> =
    Mqtt5(
        Core5(transport, connect, settings, drains, correlation, records),
        if (records === Records.None) ResultShape.Unstored else ResultShape.Stored,
    )

/** An MQTT 5.0 client over [transport], connecting as [connect], with [MqttSettings.Default]. */
internal fun Mqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
): Mqtt5<PublishResult> = Mqtt5(transport, connect, MqttSettings.Default)

internal class Core311(
    transport: Transport,
    private val connect: Mqtt311Connect,
    settings: MqttSettings,
    drains: DrainStart = ObserverDrains,
    records: Records = Records.None,
) : ClientCore<Unit, Unit>(
        transport,
        Wire311(connect, settings.limits.maxHeldMessages.coerceAtMost(MAX_WINDOW), records.lives),
        settings,
        drains,
        records,
    ) {
    override val plain: Unit get() = Unit

    private val shown = MutableStateFlow<MqttConnection>(MqttConnection.NotConnected)
    override val connection: StateFlow<MqttConnection> get() = shown

    override fun showConnected(session: BrokerSession) {
        shown.value = MqttConnection.Connected311(session)
    }

    override fun showNotConnected() {
        shown.value = MqttConnection.NotConnected
    }

    // 3.1.1 cannot lower a session's expiry in DISCONNECT: a short clean connection, once accepted, says DISCONNECT, and the
    // broker drops the session that client id held.
    override suspend fun forgetByCleanConnect(until: Nanos): ForgetOutcome {
        val clean = connect.withSessionPolicy(SessionPolicy.AlwaysClean).withWill(Mqtt311Will.None)
        val once = Core311(transport, clean, settings.withReconnect(Reconnect.Never), drains)
        return coroutineScope {
            val run = async { once.run() }
            val goodbye =
                launch {
                    once.connection.first { it is MqttConnection.Connected }
                    once.close((until.raw - transport.clock.now().raw).coerceAtLeast(0).nanoseconds)
                }
            val limit = launch { transport.clock.waitUntil(until) }
            val outcome =
                select {
                    run.onAwait { closed ->
                        if (closed.last === End.WeFinished && once.machines.atServer.goodbye == SessionAtServer.Goodbye.Said) {
                            ForgetOutcome.Forgotten
                        } else {
                            ForgetOutcome.MayRemain(WhyRemains.Failed(closed.last))
                        }
                    }
                    limit.onJoin { ForgetOutcome.MayRemain(WhyRemains.NotInTime) }
                }
            goodbye.cancel()
            limit.cancel()
            run.cancel()
            outcome
        }
    }

    override fun newBody(): PublishBody = Publish311(PLACEHOLDER, ReadBuffer.EMPTY_BUFFER, Retain.NotRetained, Delivery.AtMostOnce)

    override fun reset(
        body: PublishBody,
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        extras: Unit,
    ) = (body as Publish311).reset(topic, payload, retain, sizing(qos))

    override fun emptySize(
        topic: TopicName,
        qos: QoS,
        extras: Unit,
    ): Int = Publish311.emptySize(topic, sizing(qos))

    override fun subscribeBody(held: Held) = Subscribe311(listOf(Mqtt311Subscription(held.filter, held.qos)))

    override fun unsubscribeBody(filter: TopicFilter) = Unsubscribe311(listOf(filter))
}

internal class Core5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings,
    drains: DrainStart,
    /** The first half of its requests' Correlation Data: [correlationPrefix], or a number a test knows. */
    correlation: Long,
    records: Records,
) : ClientCore<DisconnectReason, PublishProperties>(
        transport,
        Wire5(announced(connect, settings, records.lives), records.lives),
        settings,
        drains,
        records,
    ) {
    internal val requests = RequestDesk(this, connect, correlation)

    override fun beside(scope: CoroutineScope): Job = requests.start(scope)

    override fun over(last: End) = requests.over(last)

    override fun freshSession() = requests.freshSession()

    override fun turnOf(key: String): Turn = requests.turnOf(key)

    override val plain: PublishProperties get() = PublishProperties.None

    override fun newBody(): PublishBody =
        Publish5(PLACEHOLDER, ReadBuffer.EMPTY_BUFFER, Retain.NotRetained, PublishProperties.None, Delivery.AtMostOnce)

    override fun reset(
        body: PublishBody,
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        extras: PublishProperties,
    ) = (body as Publish5).reset(topic, payload, retain, extras, sizing(qos))

    override fun emptySize(
        topic: TopicName,
        qos: QoS,
        extras: PublishProperties,
    ): Int = Publish5.emptySize(topic, extras, sizing(qos))

    private val shown = MutableStateFlow<Mqtt5Connection>(MqttConnection.NotConnected)
    override val connection: StateFlow<Mqtt5Connection> get() = shown

    override fun showConnected(session: BrokerSession) {
        shown.value = MqttConnection.Connected5(session, (wire as Wire5).grantedExpiry)
    }

    override fun showNotConnected() {
        shown.value = MqttConnection.NotConnected
    }

    // The held options are the 5.0 options byte (Mqtt5.subscribe's), built back into the codec's value.
    @OptIn(MqttCodecInternals::class)
    override fun subscribeBody(held: Held) =
        Subscribe5(
            listOf(Mqtt5Subscription(held.filter, SubscriptionOptions.wire(held.options).withMaximumQoS(held.qos))),
            SubscribeProperties.None,
            held.id,
            (wire as Wire5).idSupport,
        )

    override fun unsubscribeBody(filter: TopicFilter) = Unsubscribe5(listOf(filter), UserProperties.Empty)

    private companion object {
        fun announced(
            connect: Mqtt5Connect,
            settings: MqttSettings,
            lives: StateLives,
        ): Mqtt5Connect {
            val asked = connect.properties
            val held = settings.limits.maxHeldMessages.coerceAtMost(MAX_WINDOW)
            var announced = asked
            if (asked.receiveMaximum.value > held) announced = announced.withReceiveMaximum(ReceiveMaximum.of(held))
            // A stored message is read again when no link is there to say what its Topic Alias stood for: it must hold its own topic.
            if (lives == StateLives.InStore && asked.topicAliasMaximum > 0) announced = announced.withTopicAliasMaximum(0)
            return if (announced === asked) connect else connect.withProperties(announced)
        }
    }
}

/** As [Clock.sleepUntil], and a cancelled caller leaves at once whatever the clock does. */
internal suspend fun Clock.waitUntil(time: Nanos): Unit =
    suspendCancellableCoroutine { waiter ->
        suspend { sleepUntil(time) }.startCoroutine(Continuation(waiter.context) { waiter.resumeWith(it) })
    }

private val PLACEHOLDER = TopicName.of("-")
private const val MAX_WINDOW = 0xFFFF

/** A delivery of [qos] for sizing a body: the identifier's value does not change the size. */
private fun sizing(qos: QoS): Delivery =
    when (qos) {
        QoS.AtMostOnce -> Delivery.AtMostOnce
        QoS.AtLeastOnce -> Delivery.atLeastOnce(PacketId.of(1))
        QoS.ExactlyOnce -> Delivery.exactlyOnce(PacketId.of(1))
    }

/** The caller waited for the broker's first answer, so the core answered with it or with an end: never "placed" or "written". */
internal fun PublishAnswer.confirmed(): PublishResult =
    when (this) {
        is PublishAnswer.Acked -> result
        is PublishAnswer.Over -> unacked()
        PublishAnswer.Placed, PublishAnswer.Written -> throw IllegalStateException(
            "a publish that waits for the answer was answered with $this",
        )
    }

/** The caller waited for the write of a QoS 0 publish: written, or never left. */
internal fun PublishAnswer.unconfirmed(): Qos0PublishResult =
    when (this) {
        PublishAnswer.Written -> Qos0PublishResult.Sent
        is PublishAnswer.Over -> unsent()
        PublishAnswer.Placed, is PublishAnswer.Acked -> throw IllegalStateException(
            "a QoS 0 publish that waits for its write was answered with $this",
        )
    }

/**
 * The subscription [this] answered, run: the broker's refusal or the failure becomes the result, a grant below [atLeast] is undone before
 * [block] runs, and the subscription is left (an UNSUBSCRIBE is sent, not waited for) however [block] ends.
 */
private suspend fun <R> CallResult<Route>.during(
    atLeast: QoS,
    block: suspend MqttSubscription.() -> R,
): SubscribeResult<R> =
    fold({ subscription ->
        val granted = subscription.granted
        if (granted.level < atLeast.level) {
            subscription.leave()
            SubscribeResult.GrantedTooLow(granted, atLeast)
        } else {
            val value =
                try {
                    subscription.block()
                } finally {
                    subscription.leave()
                }
            SubscribeResult.Acked(granted, value)
        }
    }, { failure ->
        if (failure is SubscribeRefused) SubscribeResult.Refused(failure.code) else SubscribeResult.NotSubscribed(failure)
    })
