package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.machine.V5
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
 * twice as many messages per wake costs the same (as [ClientAllocationGateTest]'s receive gate); with two overlapping
 * filters, routing by their identifiers costs exactly what matching the topic costs. Each figure is the least of 8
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
        mqtt: Mqtt,
        loop: Loop,
        filter: String,
    ): Int {
        suspend {
            val sub = mqtt.subscribe(TopicFilter.of(filter), QoS.AtMostOnce).fold({ it }, { error("refused $it") })
            sub.readEach { sink += it.payload.remaining() }
        }.startCoroutine(Continuation(loop) { it.getOrThrow() })
        loop.drain()
        val written = link.writtenHex()
        link.feed(V5.subAck(written.substring(4, 8).toInt(16), QoS.AtMostOnce))
        loop.drain()
        return idOf(written)
    }

    private class Client(
        val mqtt: Mqtt,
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
     * Two overlapping filters, one message for both: a second reader is a second view of the received bytes (a slice,
     * allocated whichever way the readers were found). Routing by the two identifiers must cost exactly what routing by
     * the topic does.
     */
    @Test
    fun routingTwoReadersByIdentifiersCostsWhatMatchingTheirTopicsCosts() {
        val c = live("sensors/#", "sensors/+/b")
        val byIds = publishWithIds(Delivery.AtMostOnce, "sensors/a/b", "x".repeat(64), c.ids[0], c.ids[1])
        val byTopic = V5.publish(Delivery.AtMostOnce, "sensors/a/b", "x".repeat(64))
        for (perWake in listOf(BATCH, BATCH * 2)) {
            val id = c.wakes("5.0 QoS 0 receive, two readers, by identifiers", perWake, c.batch(byIds, perWake))
            val topic = c.wakes("5.0 QoS 0 receive, two readers, by topic (baseline)", perWake, c.batch(byTopic, perWake))
            assertEquals(topic, id, "by identifiers: $id B; by topic: $topic B per $WAKES wakes of $perWake")
        }
        assertEquals(0L, c.mqtt.unmatched)
    }

    private companion object {
        const val ROUNDS = 8
        const val BATCH = 64
        const val WAKES = 100

        /** A parked handler's resume: its continuation and its dispatch (136 B measured, as the receive gate). */
        const val WAKE_BOUND = 160
    }
}
