@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.InboundView
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.outcome.End
import com.ditchoom.sansio.call.StreamState
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A route ended from a caller's thread (a subscribe whose caller left) while the lane offers to it, model checked with
 * no receiver: once the route has ended, every message the lane routed to it has been let go of, exactly once. An
 * item that lands while the end drains is not stranded: the lane looks at the end after its offer, and a drainer looks
 * at the ring again after letting go of its claim.
 */
class RouteEndModel {
    private val core: ClientCore<*, *> = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("lincheck")).core
    private val route = route(core)
    private val made = AtomicInteger(0)
    private val released = AtomicInteger(0)

    /** One kept message over no bytes; its release is counted and must come once. */
    private fun counted(): Long {
        val once = AtomicInteger(0)
        return handleOf(
            foreignByteSegments(listOf(ReadBuffer.EMPTY_BUFFER)) {
                check(once.incrementAndGet() == 1) { "released twice" }
                released.incrementAndGet()
            },
        )
    }

    /** The lane routing one QoS 0 message to the route, as `ClientCore.deliver` does. */
    @Operation(nonParallelGroup = "lane")
    fun deliver() {
        made.incrementAndGet()
        val d = Delivery()
        d.kept.put(counted())
        d.ordered = false
        d.layout = InboundView(0)
        d.primary = d
        d.pending.store(1)
        if (!route.offer(d)) core.finish(d, failed = false)
    }

    /** The caller leaving: the route ends from the caller's thread. */
    @Operation(nonParallelGroup = "caller")
    fun leave() = route.end(End.WeFinished)

    @Validate
    fun noneStranded() {
        if (route.state.value is StreamState.Ended) check(released.get() == made.get()) { "${made.get()} routed, ${released.get()} let go" }
    }

    private companion object {
        fun route(core: ClientCore<*, *>): Route =
            Route(
                core,
                MqttSubscribe(TopicFilter.of("t"), QoS.AtMostOnce),
                4,
                context(BufferFactory.Default) {
                    EncodedTopic.encode(TopicFilter.of("t"))
                },
            )
    }
}

class RouteEndLincheckTest {
    @Test
    fun anEndFromTheCallersThreadStrandsNothingTheLaneRouted() =
        ModelCheckingOptions()
            // The kept bytes' handle table is buffer's, model checked there (ByteSegmentsLincheckTest): one step here,
            // so this checks the route's end, not the table's insides again.
            .addGuarantee(forClasses(*SEGMENT_TABLE).allMethods().treatAsAtomic())
            .iterations(60)
            .invocationsPerIteration(2_000)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(1)
            .check(RouteEndModel::class.java)
}

private val SEGMENT_TABLE =
    arrayOf(
        "com.ditchoom.buffer.pool.ByteSegments",
        "com.ditchoom.buffer.pool.ByteSegmentsKt",
        "com.ditchoom.buffer.pool.SegmentRunsKt",
        "com.ditchoom.buffer.pool.SegTable",
        "com.ditchoom.buffer.pool.SegSlot",
        "com.ditchoom.buffer.pool.SegLink",
    )
