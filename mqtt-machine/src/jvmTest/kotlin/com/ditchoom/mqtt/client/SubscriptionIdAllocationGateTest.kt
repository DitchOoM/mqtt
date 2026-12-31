package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v5.Mqtt5Connect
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
 * Routing a 5.0 PUBLISH by the Subscription Identifiers it carries costs nothing per message: with one reader, feeding
 * twice as many messages per wake costs the same (as [ClientAllocationGateTest]'s receive gate); with two or three
 * overlapping filters, each reader's own view of the bytes costs nothing per message either, by identifiers or by topic. Each figure is the least of 8
 * rounds; `jvmTest` runs it under C2, `jvmTestC1` under C1 only.
 */
class SubscriptionIdAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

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

    /** The Subscription Identifier of the SUBSCRIBE written as [hex] (small identifiers: one length byte each). */
    private fun idOf(hex: String): Int {
        check(hex.substring(10, 12) == "0b") { "no Subscription Identifier in $hex" }
        return hex.substring(12, 14).toInt(16)
    }

    private fun subscribed(
        link: MachineHarness,
        mqtt: Mqtt<*>,
        loop: Loop,
        filter: String,
    ): Int {
        suspend {
            val sub = mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QoS.AtMostOnce)).fold({ it }, { error("refused $it") })
            sub.readEach { sink += it.payload.remaining() }
        }.startCoroutine(Continuation(loop) { it.getOrThrow() })
        loop.drain()
        val written = link.writtenHex()
        link.feed(V5.subAck(written.substring(4, 8).toInt(16), QoS.AtMostOnce))
        loop.drain()
        return idOf(written)
    }

    private class Client(
        val mqtt: Mqtt<*>,
        val link: MachineHarness,
        val loop: Loop,
        val ids: List<Int>,
    )

    /** A live 5.0 client with one reader per filter in [filters], each granted; [Client.ids] are their identifiers. */
    private fun live(vararg filters: String): Client {
        val transport = VirtualTransport(VirtualClock())
        val mqtt = Mqtt5(transport, Mqtt5Connect("gate").withKeepAlive(KeepAlive.seconds(0)))
        val loop = Loop()
        (suspend { mqtt.run() }).startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        val link = transport.open()
        link.discardOutput()
        link.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
        return Client(mqtt, link, loop, filters.map { subscribed(link, mqtt, loop, it) })
    }

    private fun Client.batch(
        one: com.ditchoom.buffer.ReadBuffer,
        n: Int,
    ): PlatformBuffer {
        val b = BufferFactory.Default.allocate((one.remaining() * n).bytes)
        repeat(n) { b.write(one.slice()) }
        b.resetForRead()
        return b
    }

    private fun Client.wakes(
        name: String,
        perWake: Int,
        bytes: PlatformBuffer,
    ) = least("$name, $WAKES wakes of $perWake", WAKES * perWake) {
        for (i in 0 until WAKES) {
            bytes.position(0)
            link.feed(bytes)
            loop.drain()
        }
    }

    /** One reader: a message routed by its identifier costs what one routed by its topic does, nothing per message. */
    @Test
    fun routingByIdentifierAllocatesNothingPerMessage() {
        val c = live("sensors/+/b")
        // Its topic matches no filter: only the identifier can have routed it.
        val one = publishWithIds(Delivery.AtMostOnce, "elsewhere/x", "x".repeat(64), c.ids.single())
        val before = sink
        val small = c.wakes("5.0 QoS 0 receive by identifier", BATCH, c.batch(one, BATCH))
        assertTrue(sink > before, "the identifier routed the messages: their topic matches no filter")
        assertEquals(0L, c.mqtt.unmatched)
        val large = c.wakes("5.0 QoS 0 receive by identifier", BATCH * 2, c.batch(one, BATCH * 2))
        assertEquals(small, large, "$BATCH more messages per wake cost ${large - small} B over $WAKES wakes")
        assertTrue(small <= WAKES * WAKE_BOUND, "a wake cost ${small / WAKES} B (bound $WAKE_BOUND)")
    }

    /**
     * N overlapping filters, one message for all of them: every reader looks at the received bytes through a [ReadView] of
     * its own, pointed per message, so an extra reader costs nothing per message (a `slice()` cost 104 B). Both ways of
     * finding the readers, by the identifiers the PUBLISH carries and by its topic, must cost nothing per message for 2 and
     * for 3 readers: doubling the messages per wake changes nothing, and the two ways cost the same.
     */
    private fun manyReadersCostNothingPerMessage(filters: List<String>) {
        val c = live(*filters.toTypedArray())
        val readers = filters.size
        val byIds = publishWithIds(Delivery.AtMostOnce, "sensors/a/b", "x".repeat(64), *c.ids.toIntArray())
        val byTopic = V5.publish(Delivery.AtMostOnce, "sensors/a/b", "x".repeat(64))
        val ids = HashMap<Int, Long>()
        val topics = HashMap<Int, Long>()
        for (perWake in listOf(BATCH, BATCH * 2)) {
            val before = sink
            ids[perWake] = c.wakes("5.0 QoS 0 receive, $readers readers, by identifiers", perWake, c.batch(byIds, perWake))
            assertTrue(sink > before, "the readers received the messages")
            topics[perWake] = c.wakes("5.0 QoS 0 receive, $readers readers, by topic", perWake, c.batch(byTopic, perWake))
            assertEquals(topics.getValue(perWake), ids.getValue(perWake), "by identifiers vs by topic, $readers readers, $perWake per wake")
            assertTrue(
                ids.getValue(perWake) <= WAKES * WAKE_BOUND * readers,
                "$readers readers: a wake cost ${ids.getValue(perWake) / WAKES} B",
            )
        }
        assertEquals(
            ids.getValue(BATCH),
            ids.getValue(BATCH * 2),
            "$readers readers by identifiers: $BATCH more messages per wake cost bytes",
        )
        assertEquals(
            topics.getValue(BATCH),
            topics.getValue(BATCH * 2),
            "$readers readers by topic: $BATCH more messages per wake cost bytes",
        )
        assertEquals(0L, c.mqtt.unmatched)
    }

    @Test
    fun twoReadersCostNothingPerMessage() = manyReadersCostNothingPerMessage(listOf("sensors/#", "sensors/+/b"))

    @Test
    fun threeReadersCostNothingPerMessage() = manyReadersCostNothingPerMessage(listOf("sensors/#", "sensors/+/b", "sensors/a/#"))

    /**
     * A reader's view lasts one handler: a payload kept past it is gone (ViewGone), and receiving again from inside the
     * handler is refused as AlreadyReceiving before the view could be pointed twice (ViewInUse cannot happen: one receiver
     * at a time owns the reader's view).
     */
    @Test
    fun aViewEndsWithItsHandlerAndAReenteringReaderIsRefusedTyped() {
        val transport = VirtualTransport(VirtualClock())
        val mqtt = Mqtt5(transport, Mqtt5Connect("gate").withKeepAlive(KeepAlive.seconds(0)))
        val loop = Loop()
        (suspend { mqtt.run() }).startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        val link = transport.open()
        link.discardOutput()
        link.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
        var kept: com.ditchoom.buffer.ReadBuffer = com.ditchoom.buffer.ReadBuffer.EMPTY_BUFFER
        var reentry: Throwable = IllegalStateException("handler did not run")
        var inside = 0
        suspend {
            val sub = mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/b"), QoS.AtMostOnce)).fold({ it }, { error("refused $it") })
            sub.readEach {
                inside = it.payload.remaining()
                kept = it.payload
                reentry = runCatching { sub.readEach { } }.exceptionOrNull() ?: IllegalStateException("re-entry was accepted")
            }
        }.startCoroutine(Continuation(loop) { it.getOrThrow() })
        loop.drain()
        link.feed(V5.subAck(link.writtenHex().substring(4, 8).toInt(16), QoS.AtMostOnce))
        loop.drain()
        link.feed(V5.publish(Delivery.AtMostOnce, "a/b", "hello"))
        loop.drain()
        assertEquals(5, inside)
        assertTrue(reentry is AlreadyReceiving, "re-entry gave $reentry")
        assertTrue(
            runCatching { kept.remaining() }.exceptionOrNull() is com.ditchoom.buffer.ViewGone,
            "a kept payload is gone after its handler",
        )
    }

    private companion object {
        const val ROUNDS = 8
        const val BATCH = 64
        const val WAKES = 100

        /** A parked handler's resume: its continuation and its dispatch (136 B measured, as the receive gate). */
        const val WAKE_BOUND = 160
    }
}
