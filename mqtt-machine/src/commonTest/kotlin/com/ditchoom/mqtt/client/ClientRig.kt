package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.policy311
import com.ditchoom.mqtt.connection.policy5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals

/**
 * A client over the test kit's scripted transport on a virtual clock, all on the test's thread: no network. The test
 * plays the broker packet by packet; [step] runs every coroutine that is ready (handlers, waiting callers, the session).
 */
@OptIn(RecordsRealBytes::class)
internal class ClientRig<C : Any>(
    val proto: Proto<C>,
    private val scope: TestScope,
    settings: MqttSettings = MqttSettings.Default,
    start: SessionStart = SessionStart.Resume,
    /** Leaves CONNECT as the library's default makes it: no [start] and no Session Expiry are chosen for it. */
    automatic: Boolean = false,
    topicAliasMaximum: Int = 0,
    memory: BufferFactory = BufferFactory.managed(),
    /** What a test changes in the 3.1.1 CONNECT the rig made. */
    connect311: (Mqtt311Connect) -> Mqtt311Connect = { it },
    /** What a test changes in the 5.0 CONNECT the rig made. */
    connect5: (Mqtt5Connect) -> Mqtt5Connect = { it },
    drains: DrainStart = InlineDrains,
    /** The first half of a 5.0 client's Correlation Data, so a test can name a response that is not this client's. */
    correlation: Long = CORRELATION,
) {
    val clock = VirtualClock()
    val transport = VirtualTransport(clock, memory)
    private val dialled = LeavableDials(transport)

    /** What the client went through, kept to be replayed ([RigReplays]). */
    val recorder = Recorder(4.MiB, WhenFull.Stop)
    private val recorded = settings.withReplayIn(BufferFactory.managed(), recorder, SentBytes.Keep)

    /** The client as a replay plays it: the same CONNECT and settings. */
    val protocol: MqttProtocol
    val mqtt: Mqtt

    init {
        if (proto === V311) {
            val plain = Mqtt311Connect("rig").withKeepAlive(KeepAlive.seconds(0))
            val connect = connect311(if (automatic) plain else plain.withSessionPolicy(policy311(start)))
            mqtt = Mqtt(dialled, connect, recorded, drains)
            protocol = MqttProtocol(connect, settings)
        } else {
            val expiry = if (start == SessionStart.Resume) Interval.seconds(3600) else Interval.Absent
            val plain = Mqtt5Connect("rig").withKeepAlive(KeepAlive.seconds(0))
            val connect =
                connect5(
                    if (automatic) {
                        plain.withProperties(ConnectProperties.Default.withTopicAliasMaximum(topicAliasMaximum))
                    } else {
                        plain
                            .withSessionPolicy(policy5(start))
                            .withProperties(ConnectProperties.Default.withSessionExpiry(expiry).withTopicAliasMaximum(topicAliasMaximum))
                    },
                )
            mqtt = Mqtt5(dialled, connect, recorded, drains, correlation)
            protocol = MqttProtocol(connect, settings)
        }
        RigReplays.after(scope, this)
    }

    val owner = TestOwner(scope, clock)
    var closed: SessionClosed? = null
    lateinit var owned: OwnedMqtt<Mqtt>
    lateinit var link: MachineHarness

    fun step() = scope.testScheduler.runCurrent()

    /** Starts the client and runs it up to the dial: no link is open, so nothing can be written yet. */
    fun start() {
        owner.start(mqtt) {
            owned = it
            scope.backgroundScope.launch { closed = it.over.await() }
        }
        step()
    }

    /** Starts the client, opens its first link and answers its CONNECT with CONNACK. */
    fun live(
        present: SessionPresent = SessionPresent.Absent,
        connAck: ReadBuffer = proto.connAck(present, 0xFFFF),
    ): MachineHarness {
        start()
        return reconnect(present, connAck)
    }

    /** Opens the dial the session waits on and writes nothing back: the client's CONNECT is out and waits for its CONNACK. */
    fun dial(): MachineHarness {
        step() // what the session does while no link is up is over before one is
        link = transport.open()
        val connect = link.writtenHex()
        check(connect.startsWith("10")) { "expected CONNECT, wrote $connect" }
        step()
        return link
    }

    /** Opens the dial the session waits on and answers CONNACK. */
    fun reconnect(
        present: SessionPresent = SessionPresent.Absent,
        connAck: ReadBuffer = proto.connAck(present, 0xFFFF),
    ): MachineHarness {
        step() // what the session does while no link is up is over before one is
        link = transport.open()
        val connect = link.writtenHex()
        check(connect.startsWith("10")) { "expected CONNECT, wrote $connect" }
        link.feed(connAck)
        step()
        return link
    }

    fun feed(bytes: ReadBuffer) {
        link.feed(bytes)
        step()
    }

    /** The packets written since the last take, each as hex. */
    fun packets(): List<String> {
        val hex = link.writtenHex().replace(Regex("\\|[A-Za-z]+\\|"), "")
        val out = ArrayList<String>()
        var i = 0
        while (i < hex.length) {
            var length = 0
            var shift = 0
            var j = i + 2
            while (true) {
                val b = hex.substring(j, j + 2).toInt(16)
                j += 2
                length = length or ((b and 0x7f) shl shift)
                shift += 7
                if (b and 0x80 == 0) break
            }
            val end = j + length * 2
            out += hex.substring(i, end)
            i = end
        }
        return out
    }

    /** The packet identifier of a SUBSCRIBE / UNSUBSCRIBE (small) written as [packet]. */
    fun listId(packet: String): Int = packet.substring(4, 8).toInt(16)

    /** The packet identifier of a QoS 1/2 PUBLISH written to [topic] as [packet] (small). */
    fun publishId(
        packet: String,
        topic: String,
    ): Int {
        val at = 4 + 4 + topic.length * 2
        return packet.substring(at, at + 4).toInt(16)
    }

    /** Subscribes to [request] and answers its SUBACK granting it. */
    suspend fun subscribed(request: MqttSubscribe): MqttSubscription = subscribed(request) { mqtt.core.subscribe(it) }

    /** As [subscribed], with 5.0 subscription [options] (the client must be a [Mqtt5]). */
    suspend fun subscribed(
        request: MqttSubscribe,
        options: SubscriptionOptions,
    ): MqttSubscription = subscribed(request) { (mqtt as Mqtt5).core.subscribe(it, options.withMaximumQoS(QoS.AtMostOnce).raw) }

    private suspend fun subscribed(
        request: MqttSubscribe,
        call: suspend (MqttSubscribe) -> CallResult<MqttSubscription>,
    ): MqttSubscription {
        val answer = scope.backgroundScope.launchAnswer { call(request) }
        step()
        val sub = packets().single()
        assertEquals("8", sub.substring(0, 1), "SUBSCRIBE expected: $sub")
        feed(proto.subAck(listId(sub), request.qos))
        return answer().fold({ it }, { throw AssertionError("refused: $it") })
    }

    fun publishIn(
        delivery: Delivery,
        topic: String,
        payload: String,
    ) = feed(proto.publish(delivery, topic, payload))

    fun ack(
        type: PacketType,
        id: Int,
        reason: Int = 0,
    ): String = proto.ack(type, id, reason).hex()

    companion object {
        const val CORRELATION = 0x1122334455667788L

        fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

        fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

        fun payload(text: String): ReadBuffer = text.toReadBuffer()

        val QOS1 = QoS.AtLeastOnce
    }
}

/** [to], whose dials a cancelled session leaves at once, as a real transport's are left: the scripted ones only end when the test ends them. */
private class LeavableDials(
    private val to: VirtualTransport,
) : Transport by to {
    override suspend fun run(session: Driven): Failure =
        suspendCancellableCoroutine { waiter ->
            suspend { to.run(session) }.startCoroutine(Continuation(waiter.context) { waiter.resumeWith(it) })
        }
}

/** Starts [block] and answers a getter for its result, which must be in by the time it is called. */
internal fun <T> kotlinx.coroutines.CoroutineScope.launchAnswer(block: suspend () -> T): () -> T {
    var result: Result<T>? = null
    launch { result = runCatching { block() } }
    return { (result ?: throw AssertionError("still waiting")).getOrThrow() }
}

/** The observer's delivery job, run where the test can see it: the facts of a step are told when the step returns. */
internal object InlineDrains : DrainStart {
    override fun start(lane: ObserverLane) = lane.drain()
}
