package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.LateDuplicateAck
import com.ditchoom.mqtt.MqttViolation
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerRuleTolerated
import com.ditchoom.sansio.Tolerance
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Peer-rule checks cost nothing per packet. Three gates, each the least of 8 rounds of 5000:
 * the strict check (`rules.tolerated`), a tolerated late duplicate fed through the machine (net of the same packet
 * count of a PINGRESP, which the harness itself costs), and the same with an observer told every time.
 */
class ToleranceAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val lenient = Tolerance.none<MqttViolation>().tolerate(LateDuplicateAck)

    private inline fun least(round: () -> Unit): Long {
        repeat(40) { round() }
        var least = Long.MAX_VALUE
        repeat(8) {
            val before = threads.getCurrentThreadAllocatedBytes()
            round()
            least = minOf(least, threads.getCurrentThreadAllocatedBytes() - before)
        }
        return least
    }

    private fun refeed(
        rig: Rig<*>,
        packet: ReadBuffer,
    ): Long =
        least {
            repeat(5_000) {
                packet.position(0)
                rig.link.feed(packet)
            }
        }

    private fun settled(
        tolerance: Tolerance<MqttViolation>,
        observer: Observer,
    ): Rig<Unit> {
        val rig = Rig(V311, tolerance = tolerance, observer = observer)
        rig.live()
        rig.publish(QoS.AtLeastOnce)
        rig.link.feed(V311.ack(PacketType.PubAck, 1, 0))
        rig.written()
        return rig
    }

    @Test
    fun theStrictCheckAllocatesNothing() {
        val rig = settled(Tolerance.none(), Observer.None)
        val bytes = least { repeat(5_000) { check(!rig.machines.rules.tolerated(LateDuplicateAck)) } }
        assertEquals(0L, bytes, "strict check")
    }

    @Test
    fun aToleratedLateDuplicateAllocatesNothingBeyondTheHarness() {
        val rig = settled(lenient, Observer.None)
        val control = refeed(rig, V311.pingResp())
        val tolerated = refeed(rig, V311.ack(PacketType.PubAck, 1, 0))
        println("tolerated late duplicate, no observer: control (PINGRESP) $control B, duplicate $tolerated B per 5000 packets")
        assertEquals(control, tolerated, "tolerated vs control")
        assertFalse(rig.link.isEnded)
    }

    @Test
    fun aToleratedLateDuplicateToldToAnObserverAllocatesNothingBeyondTheHarness() {
        var told = 0L
        val sink = Observer { e: Observed -> if (e is PeerRuleTolerated) told++ }
        val rig = settled(lenient, sink)
        val control = refeed(rig, V311.pingResp())
        val tolerated = refeed(rig, V311.ack(PacketType.PubAck, 1, 0))
        println("tolerated late duplicate, observed: control $control B, duplicate $tolerated B per 5000 packets, told $told")
        assertEquals(control, tolerated, "tolerated+observed vs control")
        assertTrue(told > 0)
    }
}
