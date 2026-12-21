package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.LateDuplicateAck
import com.ditchoom.mqtt.MqttViolation
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.PeerRuleTolerated
import com.ditchoom.sansio.Shown
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Peer-rule checks cost nothing per packet. Three gates, each the least of 8 rounds of 5000:
 * the strict check (`rules.tolerated`), a tolerated late duplicate fed through the machine (net of the same packet
 * count of a PINGRESP, which the harness itself costs), and the same with an observer told every time: then one
 * fact with its detail per packet, no more.
 */
class ToleranceAllocationGateTest {
    private companion object {
        /**
         * What one tolerated duplicate told to an observer costs, exactly: the fact (a 12 B header and three 4 B references,
         * 24 B), its detail "PubAck id 1" (a 24 B String and a Latin-1 byte[11], 32 B). No lambda capture and no boxing: the
         * check is inline. The least of 8 rounds, so a JIT compile request's one-off charge does not count.
         * Per object on sans-io a10 (socket bf7a45c24, the observe() design): the fact `PeerRuleTolerated` is 32 B (12 B header + 4
         * refs: sans-io `Fact.made` (its disclosure/pass), rule, at, detail; 28 aligned to 32; it was 24 B without `made`), the detail
         * String 24 B, its byte[11] 32 B: 88 B.
         */
        const val FACT_AND_DETAIL_BYTES = 32L + 24L + 32L
    }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val lenient = PeerPolicy.strict<MqttViolation>().tolerate(LateDuplicateAck)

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

    private fun settled(peer: PeerPolicy<MqttViolation>): Rig<Unit> {
        val rig = Rig(V311, peer = peer)
        rig.live()
        rig.publish(QoS.AtLeastOnce)
        rig.link.feed(V311.ack(PacketType.PubAck, 1, 0))
        rig.written()
        return rig
    }

    @Test
    fun theStrictCheckAllocatesNothing() {
        val rig = settled(PeerPolicy.strict())
        val bytes = least { repeat(5_000) { check(!rig.machines.rules.tolerated(LateDuplicateAck) { Shown("never built") }) } }
        assertEquals(0L, bytes, "strict check")
    }

    @Test
    fun aToleratedLateDuplicateAllocatesNothingBeyondTheHarness() {
        val rig = settled(lenient)
        val control = refeed(rig, V311.pingResp())
        val tolerated = refeed(rig, V311.ack(PacketType.PubAck, 1, 0))
        println("tolerated late duplicate, no observer: control (PINGRESP) $control B, duplicate $tolerated B per 5000 packets")
        assertEquals(control, tolerated, "tolerated vs control")
        assertFalse(rig.link.isEnded)
    }

    @Test
    fun aToleratedLateDuplicateToldToAnObserverAllocatesOnlyTheFactItTells() {
        var told = 0L
        val sink = Observer { e: Observed -> if (e is PeerRuleTolerated) told++ }
        val rig = settled(lenient.withObserver(sink))
        val control = refeed(rig, V311.pingResp())
        val tolerated = refeed(rig, V311.ack(PacketType.PubAck, 1, 0))
        println("tolerated late duplicate, observed: control $control B, duplicate $tolerated B per 5000 packets, told $told")
        // The observer is promised this occurrence (PeerRuleTolerated with its detail "PubAck id 1"): the fact and its text,
        // nothing for the check itself. Unobserved the same packet costs 0 B (the test above).
        assertEquals(FACT_AND_DETAIL_BYTES * 5_000, tolerated - control, "B per 5000 tolerated packets, net of the harness")
        assertTrue(told > 0)
    }
}
