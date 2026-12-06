package com.ditchoom.mqtt

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.machine.Publish311
import com.ditchoom.mqtt.machine.Publish5
import com.ditchoom.mqtt.machine.PublishBody
import com.ditchoom.mqtt.machine.Subscribe311
import com.ditchoom.mqtt.machine.Subscribe5
import com.ditchoom.mqtt.machine.Unsubscribe311
import com.ditchoom.mqtt.machine.Unsubscribe5
import com.ditchoom.mqtt.machine.Wire311
import com.ditchoom.mqtt.machine.Wire5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Subscription
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Subscription
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.SubscribeProperties
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * An MQTT client: one session with a broker over any sans-io [Transport] (TCP, TLS, WebSocket, QUIC stream…),
 * reconnecting by its settings' plan. [Mqtt] speaks 3.1.1; [Mqtt5] speaks 5.0 and is an [Mqtt].
 *
 * ```
 * val mqtt = Mqtt(ClientSocket.transport(1883, "broker", TransportConfig()), Mqtt311Connect("sensor-7"))
 * scope.launch { mqtt.run() }                               // dials, pumps, reconnects until close()
 * mqtt.publish("sensors/7/temp", reading, QoS.AtLeastOnce)  // suspends to Acked
 * val sub = mqtt.subscribe("sensors/+/temp", QoS.AtLeastOnce).fold({ it }, { return })
 * sub.receiveEach { show(it.payload) }                      // PUBACK leaves after the block, in arrival order
 * ```
 *
 * Every call is safe from any thread, the main thread included: nothing blocks.
 */
public abstract class Mqtt internal constructor() {
    internal abstract val core: ClientCore<*>

    /** The session's life: Idle, Connecting, Live, Waiting (to dial again), Closing, Closed. */
    public val state: StateFlow<SessionState> get() = core.states.state

    /** Handlers that threw or ran past their bound: each such message was acknowledged with a failure, not redelivered. */
    public val handlerFailures: SharedFlow<HandlerFailure> get() = core.failures.asSharedFlow()

    /** Inbound messages no subscription matched. */
    public val unmatched: Long get() = core.unmatchedCount.load()

    /**
     * Runs the session until it ends: dial, pump, reconnect by the plan, until [close] or the plan gives up. Answers how
     * it ended; every live subscription ends the same way. Cancelling it ends the session. Run it once.
     */
    public abstract suspend fun run(): SessionClosed<Any?>

    /** Publishes [payload] (position to limit; read, not moved, until the publish settles) and waits for [qos]'s default milestone. */
    public suspend fun publish(
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
    ): CallResult<Published, PublishFailure> =
        core.publish(topic, payload, qos, Retain.NotRetained, defaultMilestone(qos), PublishProperties.None)

    /**
     * Publishes and waits until [until]: [PublishState.Queued] answers once placed, without waiting. Cancelling the wait
     * leaves the publish with the session, which still sends (and resends) it.
     *
     * @throws MilestoneOutOfReach when [qos] never reaches [until].
     */
    public suspend fun publish(
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Milestone,
    ): CallResult<Published, PublishFailure> = core.publish(topic, payload, qos, retain, until, PublishProperties.None)

    /** Publishes and answers once placed, with a handle whose state follows it to its end. */
    public suspend fun publishTracked(
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
    ): PublishHandle = core.publishTracked(topic, payload, qos, retain, PublishProperties.None)

    /** Subscribes to [filter] at [qos]: the stream once the server granted it. */
    public suspend fun subscribe(
        filter: String,
        qos: QoS,
    ): CallResult<MqttSubscription<Any?>, SubscribeFailure> = subscribe(MqttSubscribe(filter, qos))

    /** Subscribes as [request] says. */
    public abstract suspend fun subscribe(request: MqttSubscribe): CallResult<MqttSubscription<Any?>, SubscribeFailure>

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

    @PublishedApi internal fun lagVersion(): Long = core.machines.lagVersionNow()

    @PublishedApi internal fun lagCount(): Long = core.machines.lagCountNow()

    @PublishedApi internal fun lagSince(): Long = core.machines.lagSinceNow()

    /** Ends the session in order: DISCONNECT, then no reconnect; aborts if the link is still up after the settings' close bound. */
    public fun close(): Unit = core.close()

    internal companion object {
        fun defaultMilestone(qos: QoS): Milestone =
            when (qos) {
                QoS.AtMostOnce -> PublishState.Written
                QoS.AtLeastOnce -> PublishState.Acked
                QoS.ExactlyOnce -> PublishState.Completed
            }
    }
}

/** An MQTT 3.1.1 client over [transport], connecting as [connect]. */
public fun Mqtt(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings,
): Mqtt = Mqtt311Client(Core311(transport, connect, settings))

/** An MQTT 3.1.1 client over [transport], connecting as [connect], with [MqttSettings.Default]. */
public fun Mqtt(
    transport: Transport,
    connect: Mqtt311Connect,
): Mqtt = Mqtt(transport, connect, MqttSettings.Default)

private class Mqtt311Client(
    override val core: Core311,
) : Mqtt() {
    override suspend fun run(): SessionClosed<Unit> = core.run()

    override suspend fun subscribe(request: MqttSubscribe): CallResult<MqttSubscription<Unit>, SubscribeFailure> = core.subscribe(request)

    override fun toString(): String = "Mqtt(3.1.1, ${state.value})"
}

/**
 * An MQTT 5.0 client. Ends carry 5.0's [DisconnectReason]; publishes may carry [PublishProperties]. The Receive Maximum
 * announced is the smaller of CONNECT's and the settings' `maxHeldMessages`.
 */
public class Mqtt5 internal constructor(
    override val core: Core5,
) : Mqtt() {
    override suspend fun run(): SessionClosed<DisconnectReason> = core.run()

    override suspend fun subscribe(request: MqttSubscribe): CallResult<MqttSubscription<DisconnectReason>, SubscribeFailure> =
        core.subscribe(request)

    /** As [Mqtt.publish] with [until], carrying [properties]. */
    public suspend fun publish(
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        until: Milestone,
        properties: PublishProperties,
    ): CallResult<Published, PublishFailure> = core.publish(topic, payload, qos, retain, until, properties)

    override fun toString(): String = "Mqtt5(${state.value})"
}

/** An MQTT 5.0 client over [transport], connecting as [connect]. */
public fun Mqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings,
): Mqtt5 = Mqtt5(Core5(transport, connect, settings))

/** An MQTT 5.0 client over [transport], connecting as [connect], with [MqttSettings.Default]. */
public fun Mqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
): Mqtt5 = Mqtt5(transport, connect, MqttSettings.Default)

internal class Core311(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings,
) : ClientCore<Unit>(transport, Wire311(connect, settings.limits.maxHeldMessages.coerceAtMost(MAX_WINDOW)), settings) {
    override fun newBody(): PublishBody = Publish311(PLACEHOLDER, ReadBuffer.EMPTY_BUFFER, Retain.NotRetained, Delivery.AtMostOnce)

    override fun reset(
        body: PublishBody,
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        properties: PublishProperties,
    ) = (body as Publish311).reset(topic, payload, retain, sizing(qos))

    override fun subscribeBody(requests: List<MqttSubscribe>) = Subscribe311(requests.map { Mqtt311Subscription(it.filter, it.qos) })

    override fun unsubscribeBody(filter: String) = Unsubscribe311(listOf(filter))
}

internal class Core5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings,
) : ClientCore<DisconnectReason>(transport, Wire5(announced(connect, settings)), settings) {
    override fun newBody(): PublishBody =
        Publish5(PLACEHOLDER, ReadBuffer.EMPTY_BUFFER, Retain.NotRetained, PublishProperties.None, Delivery.AtMostOnce)

    override fun reset(
        body: PublishBody,
        topic: String,
        payload: ReadBuffer,
        qos: QoS,
        retain: Retain,
        properties: PublishProperties,
    ) = (body as Publish5).reset(topic, payload, retain, properties, sizing(qos))

    override fun subscribeBody(requests: List<MqttSubscribe>) =
        Subscribe5(requests.map { Mqtt5Subscription(it.filter, SubscriptionOptions.of(it.qos)) }, SubscribeProperties.None)

    override fun unsubscribeBody(filter: String) = Unsubscribe5(listOf(filter), UserProperties.Empty)

    private companion object {
        fun announced(
            connect: Mqtt5Connect,
            settings: MqttSettings,
        ): Mqtt5Connect {
            val asked = connect.properties.receiveMaximum.value
            val held = settings.limits.maxHeldMessages.coerceAtMost(MAX_WINDOW)
            return if (asked <= held) connect else connect.withProperties(connect.properties.withReceiveMaximum(ReceiveMaximum.of(held)))
        }
    }
}

private const val PLACEHOLDER = "-"
private const val MAX_WINDOW = 0xFFFF

/** A delivery of [qos] for sizing a body: the identifier's value does not change the size. */
private fun sizing(qos: QoS): Delivery =
    when (qos) {
        QoS.AtMostOnce -> Delivery.AtMostOnce
        QoS.AtLeastOnce -> Delivery.atLeastOnce(PacketId.of(1))
        QoS.ExactlyOnce -> Delivery.exactlyOnce(PacketId.of(1))
    }
