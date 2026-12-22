package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Publish311
import com.ditchoom.mqtt.connection.Publish5
import com.ditchoom.mqtt.connection.PublishBody
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The client adds no allocation to a QoS 0 message, either way:
 * - a publish from the caller through the session's lane to the link's output costs exactly what the codec's own write
 *   of that PUBLISH into the same kind of buffer costs (the baseline, measured alongside). The kit's link is a heap
 *   buffer, where buffer's JVM `writeString` still wraps the topic in a CharBuffer (56 B); into a native buffer, as
 *   socket's transports write, it is 0;
 * - a message from the link through routing and the hand-off to its handler costs nothing per message: feeding twice as
 *   many messages per wake costs the same, with the handler a plain lambda (`readEach` takes a `FlowCollector`; a
 *   suspend-lambda handler cost its frame, 40 B a message, under C1). What a wake costs (the parked consumer's
 *   continuation) is bounded.
 * Everything runs on the test's thread over the kit's scripted transport. Each figure is the least of 8 rounds;
 * `jvmTest` runs them under C2, `jvmTestC1` under C1 only.
 */
@OptIn(MqttGeneratedApi::class, com.ditchoom.mqtt.MqttCodecInternals::class)
class ClientAllocationGateTest {
    @PublishedApi internal val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

    private fun start(block: suspend () -> Unit) = block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

    /** A dispatcher that queues: what it is given runs at [drain], as a real one runs it after the lane's turn. */
    private class Loop : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>(64)

        override fun dispatch(
            context: kotlin.coroutines.CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun drain() {
            while (true) (queue.removeFirstOrNull() ?: return).run()
        }
    }

    private inline fun least(
        name: String,
        perRound: Int,
        round: () -> Unit,
    ): Long {
        repeat(ROUNDS * 3) { round() }
        var least = Long.MAX_VALUE
        repeat(ROUNDS) {
            val before = threads.getCurrentThreadAllocatedBytes()
            round()
            least = minOf(least, threads.getCurrentThreadAllocatedBytes() - before)
        }
        println("ALLOC client $name: least of $ROUNDS rounds of $perRound = $least B")
        return least
    }

    private class Live(
        val mqtt: Mqtt,
        val link: MachineHarness,
    )

    private fun <C : Any> live(proto: Proto<C>): Live {
        val transport = VirtualTransport(VirtualClock())
        val mqtt =
            if (proto === V311) {
                Mqtt(transport, Mqtt311Connect("gate").withKeepAlive(KeepAlive.seconds(0)))
            } else {
                Mqtt5(transport, Mqtt5Connect("gate").withKeepAlive(KeepAlive.seconds(0)))
            }
        start { mqtt.run() }
        val link = transport.open()
        link.discardOutput()
        link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        return Live(mqtt, link)
    }

    private fun <C : Any> publishes(proto: Proto<C>) {
        val c = live(proto)
        val payload = BufferFactory.Default.allocate(64.bytes)
        payload.writeBytes(ByteArray(64), 0, 64)
        payload.resetForRead()
        // The kit's link writes into a managed (heap) buffer; the baseline writes into the same kind.
        val out = BufferFactory.managed().allocate(1024.bytes)
        val sensors = TopicName.of("sensors/a/b")
        val body: PublishBody =
            if (proto === V311) {
                Publish311(sensors, payload, Retain.NotRetained, Delivery.AtMostOnce)
            } else {
                Publish5(sensors, payload, Retain.NotRetained, PublishProperties.None, Delivery.AtMostOnce)
            }
        val codec =
            least("${proto.name} QoS 0 PUBLISH, the codec's write alone (baseline)", OPS) {
                for (i in 0 until OPS) {
                    out.position(0)
                    body.write(out, Delivery.AtMostOnce)
                }
            }
        var client = 0L
        start {
            client =
                least("${proto.name} QoS 0 publish, caller to link output", OPS) {
                    for (i in 0 until OPS) {
                        c.mqtt.core.publish(sensors, payload, QoS.AtMostOnce, Retain.NotRetained, Until.Placed)
                        c.link.discardOutput()
                    }
                }
        }
        assertEquals(codec, client, "${proto.name}: a QoS 0 publish allocated $client B per $OPS; the codec's write alone $codec B")
        // The same message, the caller writing the payload straight into the queue's memory (no copy): also nothing beyond the codec.
        val fill: (com.ditchoom.buffer.WriteBuffer) -> Unit = { out -> out.writeBytes(ZEROS, 0, 64) }
        var writing = 0L
        start {
            writing =
                least("${proto.name} QoS 0 publishWriting, caller writes into the queue's memory", OPS) {
                    for (i in 0 until OPS) {
                        c.mqtt.publishWriting(sensors, QoS.AtMostOnce, Retain.NotRetained, Until.Placed, 64, fill)
                        c.link.discardOutput()
                    }
                }
        }
        assertEquals(codec, writing, "${proto.name}: publishWriting allocated $writing B per $OPS; the codec's write alone $codec B")
        // Speed, both ways (not asserted: a machine's speed is not a gate): copy in, and write in place.
        for (size in intArrayOf(64, 1_024, 16_384)) repeat(3) { timed(c, sensors, size) }
    }

    private fun timed(
        c: Live,
        sensors: TopicName,
        size: Int,
    ) {
        val payload = BufferFactory.Default.allocate(size.bytes)
        payload.writeBytes(ZEROS, 0, size)
        payload.resetForRead()
        val fill: (com.ditchoom.buffer.WriteBuffer) -> Unit = { out -> out.writeBytes(ZEROS, 0, size) }
        var copy = 0L
        var place = 0L
        start {
            val t0 = System.nanoTime()
            for (i in 0 until OPS) {
                c.mqtt.core.publish(sensors, payload, QoS.AtMostOnce, Retain.NotRetained, Until.Placed)
                c.link.discardOutput()
            }
            copy = System.nanoTime() - t0
            val t1 = System.nanoTime()
            for (i in 0 until OPS) {
                c.mqtt.publishWriting(sensors, QoS.AtMostOnce, Retain.NotRetained, Until.Placed, size, fill)
                c.link.discardOutput()
            }
            place = System.nanoTime() - t1
        }
        println("TIME $size B QoS 0: publish (copy in) ${copy / OPS} ns/op, publishWriting (in place) ${place / OPS} ns/op")
    }

    private fun <C : Any> receives(proto: Proto<C>) {
        val c = live(proto)
        val loop = Loop()
        suspend {
            val sub =
                c.mqtt.core
                    .subscribe(
                        MqttSubscribe(TopicFilter.of("sensors/+/b"), QoS.AtMostOnce),
                    ).fold({ it }, { error("refused $it") })
            sub.readEach { sink += it.payload.remaining() }
        }.startCoroutine(Continuation(loop) { it.getOrThrow() })
        loop.drain()
        val written = c.link.writtenHex()
        c.link.feed(proto.subAck(written.substring(4, 8).toInt(16), QoS.AtMostOnce))
        loop.drain()
        val one = proto.publish(Delivery.AtMostOnce, "sensors/a/b", "x".repeat(64))

        fun batch(n: Int): PlatformBuffer {
            val b = BufferFactory.Default.allocate((one.remaining() * n).bytes)
            repeat(n) { b.write(one.slice()) }
            b.resetForRead()
            return b
        }

        fun wakes(
            perWake: Int,
            bytes: PlatformBuffer,
        ) = least("${proto.name} QoS 0 receive, link to handler, $WAKES wakes of $perWake", WAKES * perWake) {
            for (i in 0 until WAKES) {
                bytes.position(0)
                c.link.feed(bytes)
                loop.drain()
            }
        }
        val small = wakes(BATCH, batch(BATCH))
        val large = wakes(BATCH * 2, batch(BATCH * 2))
        assertEquals(small, large, "${proto.name}: $BATCH more messages per wake cost ${large - small} B over $WAKES wakes")
        assertTrue(small <= WAKES * WAKE_BOUND, "${proto.name}: a wake cost ${small / WAKES} B (bound $WAKE_BOUND)")
    }

    /**
     * A message received through what generated code builds (`incomingFrom(LevelReader { ... }, decode).readEach { levels, message -> }`)
     * costs what the same reading costs written by hand against the subscription (the levels read in place from the topic's bytes,
     * the payload decoded, the handler called): the same number, exactly, for each message, and the same for twice as many per wake.
     */
    private fun <C : Any> generatedReceives(proto: Proto<C>) {
        fun cost(
            name: String,
            handler: suspend (com.ditchoom.mqtt.client.MqttSubscription) -> Unit,
        ): Pair<Long, Long> {
            val c = live(proto)
            val loop = Loop()
            suspend {
                val sub =
                    c.mqtt.core
                        .subscribe(MqttSubscribe(TopicFilter.of("sensors/+/b"), QoS.AtMostOnce))
                        .fold({ it }, { error("refused $it") })
                handler(sub)
            }.startCoroutine(Continuation(loop) { it.getOrThrow() })
            loop.drain()
            val written = c.link.writtenHex()
            c.link.feed(proto.subAck(written.substring(4, 8).toInt(16), QoS.AtMostOnce))
            loop.drain()
            val one = proto.publish(Delivery.AtMostOnce, "sensors/7/b", "x".repeat(64))

            fun batch(n: Int): PlatformBuffer {
                val b = BufferFactory.Default.allocate((one.remaining() * n).bytes)
                repeat(n) { b.write(one.slice()) }
                b.resetForRead()
                return b
            }

            fun wakes(
                perWake: Int,
                bytes: PlatformBuffer,
            ) = least("${proto.name} QoS 0 receive with levels, $name, $WAKES wakes of $perWake", WAKES * perWake) {
                for (i in 0 until WAKES) {
                    bytes.position(0)
                    c.link.feed(bytes)
                    loop.drain()
                }
            }
            return wakes(BATCH, batch(BATCH)) to wakes(BATCH * 2, batch(BATCH * 2))
        }

        val byHand =
            cost("by hand") { sub ->
                val text = com.ditchoom.mqtt.TopicLevelText()
                sub.readEach { message ->
                    message.topic.levelAt(1, text)
                    val level = apiParseDecimal(text).toInt()
                    val decoded = message.payload.remaining()
                    sink += level + decoded
                }
            }
        val generated =
            cost("generated shape") { sub ->
                sub
                    .incomingFrom(
                        LevelReader<Int> { levels, into ->
                            if (levels.count != 3 || !apiIsDecimal(levels[1], -2147483648L, 2147483647L)) {
                                return@LevelReader into.invalid()
                            }
                            into.found(apiParseDecimal(levels[1]).toInt())
                        },
                        { it.remaining() },
                    ).readEach { level, decoded -> sink += level + decoded }
            }
        val c1Only = ManagementFactory.getRuntimeMXBean().inputArguments.contains("-XX:TieredStopAtLevel=1")
        if (c1Only) {
            // The generated reader hands each message to the caller's `suspend (Levels, T) -> Unit` through an interface: that block is an
            // object made for each call (one suspend-lambda instance, 48 B) where C2 would take it away. By hand, written inline, there is
            // none. That object, and nothing more, for each message, at either batch.
            val messages = (WAKES * BATCH).toLong()
            val extra = ((generated.second - generated.first) - (byHand.second - byHand.first)) / messages
            assertTrue(
                extra <= SUSPEND_BLOCK_BYTES,
                "${proto.name}: the generated receive costs $extra B for each message over by hand (bound $SUSPEND_BLOCK_BYTES)",
            )
            assertTrue(
                generated.first <= byHand.first + messages * SUSPEND_BLOCK_BYTES,
                "${proto.name}: generated receive ${generated.first} B per wakes; by hand ${byHand.first} B",
            )
            return
        }
        assertEquals(
            byHand.first,
            generated.first,
            "${proto.name}: generated receive ${generated.first} B per wakes; by hand ${byHand.first} B",
        )
        assertEquals(
            byHand.second,
            generated.second,
            "${proto.name}: at twice the batch: generated ${generated.second} B; by hand ${byHand.second} B",
        )
        assertEquals(generated.first, generated.second, "${proto.name}: more messages per wake cost more")
    }

    @Test
    fun mqtt311GeneratedReceive() = generatedReceives(V311)

    @Test
    fun mqtt5GeneratedReceive() = generatedReceives(V5)

    /** A value of a fixed size 64: the encode of the generated call and the hand-written one are the same bytes. */
    private object Fixed64 : com.ditchoom.buffer.codec.Encoder<Int> {
        override fun encode(
            buffer: com.ditchoom.buffer.WriteBuffer,
            value: Int,
            context: com.ditchoom.buffer.codec.EncodeContext,
        ) {
            buffer.writeBytes(ZEROS, 0, 64)
        }

        override fun wireSize(
            value: Int,
            context: com.ditchoom.buffer.codec.EncodeContext,
        ) = SIZE
    }

    /**
     * What generated code calls (`publishAtMostOnce(topic, value, codec)`) costs what the hand-written `publishWriting` with the same
     * encode costs plus [GENERATED_OVERHEAD] (the one suspend frame of the wrapper, `publishAtMostOnce`, which keeps its parameters and the growth loop's locals across the call into the queue; no closure is made): the size
     * probe, the growth loop and the failure mapping add nothing else.
     */
    private val preparedTopic = TopicName.parse("sensors/a/b")

    /** The body `mqtt-ksp` writes for `@Publish("sensors/a/b", qos = AtMostOnce)`: the topic parsed once, then the one call. */
    private suspend fun generatedBody(mqtt: Mqtt): Qos0PublishResult {
        val topic = preparedTopic.orReturn { return Qos0PublishResult.notSent(it) }
        return mqtt.publishAtMostOnce(topic, 1, Fixed64)
    }

    private fun <C : Any> generatedPublishes(proto: Proto<C>) {
        val c = live(proto)
        val sensors = TopicName.of("sensors/a/b")
        val write: (
            com.ditchoom.buffer.WriteBuffer,
        ) -> Unit = { out -> Fixed64.encode(out, 1, com.ditchoom.buffer.codec.EncodeContext.Empty) }
        var byHand = 0L
        var generated = 0L
        var body = 0L
        start {
            byHand =
                least("${proto.name} QoS 0 publishWriting (hand-written)", OPS) {
                    for (i in 0 until OPS) {
                        c.mqtt.publishWriting(sensors, QoS.AtMostOnce, Retain.NotRetained, Until.Written, 64, write)
                        c.link.discardOutput()
                    }
                }
            generated =
                least("${proto.name} QoS 0 mqtt.publishAtMostOnce(topic, value, codec), written by hand", OPS) {
                    for (i in 0 until OPS) {
                        c.mqtt.publishAtMostOnce(sensors, 1, Fixed64)
                        c.link.discardOutput()
                    }
                }
            body =
                least("${proto.name} QoS 0 the generated function's body (fixed topic prepared once)", OPS) {
                    for (i in 0 until OPS) {
                        generatedBody(c.mqtt)
                        c.link.discardOutput()
                    }
                }
        }
        // The call a person writes against the client: its own pinned number over the raw queue write, the one suspend frame named above.
        assertEquals(
            byHand + GENERATED_OVERHEAD * OPS,
            generated,
            "${proto.name}: mqtt.publishAtMostOnce(topic, value, codec) allocated $generated B per $OPS; publishWriting $byHand B plus $GENERATED_OVERHEAD each",
        )
        // What the generator writes costs what that call costs: nothing is added by generating it.
        assertEquals(generated, body, "${proto.name}: the generated body allocated $body B per $OPS; the same call by hand $generated B")
    }

    @Test
    fun mqtt311GeneratedPublish() = generatedPublishes(V311)

    @Test
    fun mqtt5GeneratedPublish() = generatedPublishes(V5)

    @Test
    fun mqtt311Publish() = publishes(V311)

    @Test
    fun mqtt5Publish() = publishes(V5)

    @Test
    fun mqtt311Receive() = receives(V311)

    @Test
    fun mqtt5Receive() = receives(V5)

    private companion object {
        val SIZE =
            com.ditchoom.buffer.codec.WireSize
                .exact(64.bytes)
        const val GENERATED_OVERHEAD = 152L
        const val SUSPEND_BLOCK_BYTES = 48L
        const val ROUNDS = 8
        val ZEROS = ByteArray(16_384)
        const val OPS = 10_000
        const val BATCH = 64
        const val WAKES = 100

        /** A parked handler's resume: its continuation and its dispatch (136 B measured). */
        const val WAKE_BOUND = 160
    }
}
