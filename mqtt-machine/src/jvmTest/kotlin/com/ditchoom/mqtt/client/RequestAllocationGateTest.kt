package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.wire.PublishProperties
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What one warm request costs: the reply topic is subscribed, the client has asked before. Everything runs on the test's thread. */
class RequestAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Loop : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>(64)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun drain() {
            while (true) (queue.removeFirstOrNull() ?: return).run()
        }
    }

    /** Only what runs inside [counted] is counted: the client's own work, not how the test reads what it wrote. */
    private inner class Meter {
        var bytes = 0L

        inline fun counted(block: () -> Unit) {
            val before = threads.currentThreadAllocatedBytes
            block()
            bytes += threads.currentThreadAllocatedBytes - before
        }
    }

    private inner class Warm {
        val loop = Loop()
        val transport = VirtualTransport(VirtualClock())
        val mqtt =
            Mqtt5(
                transport,
                Mqtt5Connect("gate").withKeepAlive(KeepAlive.seconds(0)),
                MqttSettings.Default,
                InlineDrains,
                ClientRig.CORRELATION,
            )
        val link: MachineHarness
        val topic = TopicName.of("sensors/a/calibrate")
        val payload: PlatformBuffer = BufferFactory.Default.allocate(64.bytes)
        val decode: (ReadBuffer) -> String = { "answer" }
        val meter = Meter()
        var responseId = 0

        init {
            suspend { mqtt.run() }.startCoroutine(Continuation(loop) { it.getOrThrow() })
            loop.drain()
            link = transport.open()
            link.discardOutput()
            link.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
            loop.drain()
            payload.writeBytes(ByteArray(64), 0, 64)
            payload.resetForRead()
        }

        fun written(): String = link.writtenHex()

        fun feed(bytes: ReadBuffer) =
            meter.counted {
                link.feed(bytes)
                loop.drain()
            }

        fun request() {
            lateinit var handle: RequestHandle<String>
            meter.counted {
                handle = mqtt.requestTracked(topic, payload, Confirmed.AtLeastOnce, decode)
                loop.drain()
            }
            val first = written()
            val question =
                if (first.startsWith("82")) {
                    feed(V5.subAckRaw(first.substring(4, 8).toInt(16), 1))
                    RequestRig.questionIn(written())
                } else {
                    RequestRig.questionIn(first)
                }
            val ack = V5.ack(PacketType.PubAck, question.id, 0)
            val properties =
                PublishProperties.None.withCorrelationData(BinaryProperty.Present(RequestRig.fromHex(question.correlation)))
            responseId = responseId % 1000 + 1
            val response =
                RequestRig.publishWith(Delivery.atLeastOnce(PacketId.of(responseId)), "clients/gate/replies", "answer", properties)
            feed(ack)
            feed(response)
            assertIs<RequestResult.Response<String>>(assertIs<RequestState.Ended<String>>(handle.state.value).result)
            link.discardOutput()
        }

        fun publish() {
            lateinit var handle: PublishHandle
            meter.counted {
                suspend { handle = mqtt.publishTracked(topic, payload, Confirmed.AtLeastOnce) }
                    .startCoroutine(Continuation(loop) { it.getOrThrow() })
                loop.drain()
            }
            val at = 4 + 4 + topic.utf8Length * 2
            feed(V5.ack(PacketType.PubAck, written().substring(at, at + 4).toInt(16), 0))
            assertIs<PublishState.Ended.Acked>(handle.state.value)
        }
    }

    private fun least(
        name: String,
        warm: Warm,
        one: () -> Unit,
    ): Long {
        repeat(20_000) { one() }
        var least = Long.MAX_VALUE
        repeat(200) {
            warm.meter.bytes = 0
            one()
            least = minOf(least, warm.meter.bytes)
        }
        println("ALLOC $name: $least B")
        return least
    }

    /** The runtime this gate runs on: `jvmTestC1` has no C2, so what C2's escape analysis removes is there. */
    private val c1Only = ManagementFactory.getRuntimeMXBean().inputArguments.contains("-XX:TieredStopAtLevel=1")

    @Test
    fun aWarmRequestAndItsResponseCostAPublishAndOneSmallEntry() {
        val warm = Warm()
        least("tracked publish and its PUBACK", warm, warm::publish)
        val request = least("tracked request, its PUBACK and its response", warm, warm::request)
        if (c1Only) {
            assertEquals(
                REQUEST,
                request,
            )
        } else {
            assertTrue(request <= REQUEST, "$request B; C2 only ever removes some of C1's $REQUEST")
        }
        assertEquals(
            0,
            warm.mqtt.core.requests
                .openCount(),
        )
        assertEquals(
            1,
            warm.mqtt.core
                .everMade()
                .size,
            "one pooled operation served them all",
        )
    }

    /** Requests that wait together (the reply topic is not granted yet): one more costs the same however many wait. */
    @Test
    fun oneMoreRequestCostsTheSameHoweverManyWait() {
        val warm = Warm()
        val costs =
            List(8) {
                warm.meter.bytes = 0
                repeat(1_000) {
                    warm.meter.counted {
                        warm.mqtt.requestTracked(warm.topic, warm.payload, Confirmed.AtLeastOnce, warm.decode)
                        warm.loop.drain()
                    }
                }
                warm.meter.bytes / 1_000
            }
        println("ALLOC one more waiting request, for each 1,000 that wait: $costs B")
        // The first thousand warms up. A cost that grows with the number waiting adds thousands of bytes from step to step (it was 8,000).
        val steady = costs.drop(1)
        assertTrue(steady.max() - steady.min() < 100, "it grows with the number waiting: $costs")
        assertTrue(steady.max() <= WAITING_BOUND, "$costs")
    }

    private companion object {
        /** Exact under C1, for one request with its PUBACK and its response. A tracked publish and its PUBACK are 360 B there. */
        const val REQUEST = 672L

        /** A request that waits holds a pooled operation of its own with its payload copy, and a coroutine. */
        const val WAITING_BOUND = 2_500L
    }
}
