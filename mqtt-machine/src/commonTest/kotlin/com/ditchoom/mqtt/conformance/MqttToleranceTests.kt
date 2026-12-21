package com.ditchoom.mqtt.conformance

import com.ditchoom.mqtt.client.LateDuplicateAck
import com.ditchoom.mqtt.client.MqttConformance
import com.ditchoom.mqtt.client.MqttSettings
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.ReservedAckCode
import com.ditchoom.mqtt.client.UnexpectedPacket
import com.ditchoom.mqtt.client.UnknownPacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.Provocation
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.testkit.conformance.checkToleranceLedger
import kotlin.test.Test
import kotlin.test.assertEquals

/** [MqttConformance] plus the server bytes of one version that provoke each leaf a byte stream can. */
internal class MqttProvoker<C : Any>(
    private val proto: Proto<C>,
) : Conformance<MqttViolation> by MqttConformance {
    override fun provoke(leaf: MqttViolation): Provocation =
        when (leaf) {
            is LateDuplicateAck -> Provocation.Bytes(bytes { out -> repeat(2) { out.write(proto.ack(PacketType.PubAck, 1, 0)) } })
            is UnknownPacketId -> Provocation.Bytes(proto.ack(PacketType.PubAck, 7, 0))
            is ReservedAckCode -> Provocation.Bytes(proto.subAckRaw(1, 0x05))
            is UnexpectedPacket -> Provocation.Bytes(proto.pingReq())
            else -> Provocation.NotByBytes
        }
}

/**
 * The guard that a leniency cannot become a default or lose its test: every Tolerable leaf has a lenient row in each
 * version's lenient table, no other leaf has one, and the settings' default tolerates nothing.
 */
internal class MqttToleranceLedgerTest {
    private fun lenientLeaves(table: ClientTable<*>): List<Violation> =
        table.cases.flatMap { case ->
            case.verdict.lines
                .filter { it.startsWith("tolerated(") }
                .map { line -> MqttConformance.leaves.single { it.path == line.removePrefix("tolerated(").removeSuffix(")") } }
        }

    @Test
    fun everyTolerableLeafHasALenientRowInEachVersionAndNothingElseDoes() {
        checkToleranceLedger(MqttConformance, lenientLeaves(Mqtt311LenientClientTable()), MqttSettings.Default.peer)
        checkToleranceLedger(MqttConformance, lenientLeaves(Mqtt5LenientClientTable()), MqttSettings.Default.peer)
    }

    @Test
    fun onlyTheLateDuplicateIsRelaxable() {
        assertEquals(listOf<MqttViolation>(LateDuplicateAck), MqttConformance.tolerable)
        // Not Tolerable, so `MqttSettings.tolerate(UnknownPacketId(...))` and `.tolerate(ReservedAckCode(...))` do not compile.
        check(MqttConformance.leaves.filterIsInstance<Tolerable<*>>().size == 1)
    }

    @Test
    fun everyVersionProvokesTheLeavesItCan() {
        for (proto in listOf<Proto<*>>(V311, V5)) {
            val kit = MqttProvoker(proto as Proto<Any>)
            for (leaf in listOf(LateDuplicateAck, UnexpectedPacket(PacketType.PingReq), ReservedAckCode(PacketType.SubAck, 5))) {
                check(kit.provoke(leaf) is Provocation.Bytes) { "${proto.name} cannot provoke ${leaf.path}" }
            }
        }
    }
}
