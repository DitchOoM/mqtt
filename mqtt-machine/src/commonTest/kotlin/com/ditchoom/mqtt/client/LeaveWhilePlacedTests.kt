package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A subscriber leaves in the very moment its SUBSCRIBE is placed, at each point between the session's `reserve` and its `submit` where
 * another thread could be: forced, on one thread. The recording's clock is read at those points, and there the caller leaves; the lane's
 * pass runs right there too.
 */
@OptIn(RecordsRealBytes::class)
class LeaveWhilePlacedTests {
    private class Interleaving(
        private val clock: Clock,
    ) : Clock by clock {
        var reads = 0
        var at = -1
        var then: () -> Unit = {}

        override fun now(): Nanos {
            if (reads++ == at) then()
            return clock.now()
        }
    }

    /** Runs what it is given right where it is given, also inside what it runs already (`Unconfined` would queue that). */
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    /** Answers how many times the clock was read while the SUBSCRIBE was placed, so the test can go through all of them. */
    private fun leaveAt(point: Int): Int {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val between = Interleaving(clock)
        transport.replaying = Replaying.of(Recorder(1_000_000.bytes, WhenFull.Stop), between, BufferFactory.managed())
        val core = Core311(transport, Mqtt311Connect("rig"), MqttSettings.Default)
        val scope = CoroutineScope(Here + Job())
        scope.launch { core.run() }
        val caller = Job()
        between.reads = 0
        between.at = point
        between.then = { caller.cancel() }
        CoroutineScope(Here + caller).launch { core.subscribe(MqttSubscribe(TopicFilter.of("t"), QoS.AtLeastOnce)) }
        val reads = between.reads
        between.at = -1
        caller.cancel()
        assertEquals(0, core.unsettled(), "left at point $point: the place is held for nobody")
        val link = transport.open()
        link.discardOutput()
        link.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
        assertEquals("", link.writtenHex(), "left at point $point: nothing is subscribed")
        scope.cancel()
        return reads
    }

    @Test
    fun aSubscriberThatLeavesWhileItsSubscribeIsPlacedHoldsNoPlaceAndSendsNothing() {
        val points = leaveAt(-1)
        assertEquals(true, points >= 2, "the clock is read at $points points: too few to be between reserve and submit")
        for (point in 0 until points) leaveAt(point)
    }
}
