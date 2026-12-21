package com.ditchoom.mqtt.client

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The owner-approved defaults hold in the types: a reserved SUBACK code and an acknowledgement for a packet identifier
 * that was never used are refused, and `tolerate` does not take them (the compiler refuses the line). The control, the
 * one relaxable leaf, compiles, so a refusal is the type's and not a typo's.
 */
class OnlyLateDuplicateAckIsTolerableTest {
    private val prelude = "package probe\nimport com.ditchoom.mqtt.*\nimport com.ditchoom.mqtt.PacketType\n"

    private fun refused(line: String) {
        val r = CompileProbe.compile(prelude + line + "\n")
        assertIs<CompileProbe.Result.Refused>(r)
        assertTrue(r.messages.isNotEmpty())
    }

    @Test
    fun theControlCompiles() {
        val r = CompileProbe.compile(prelude + "fun f() = MqttSettings.Default.tolerate(LateDuplicateAck)\n")
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun aReservedSubAckCodeCannotBeTolerated() = refused("fun f() = MqttSettings.Default.tolerate(ReservedAckCode(PacketType.SubAck, 5))")

    @Test
    fun anAckForANeverUsedIdCannotBeTolerated() = refused("fun f() = MqttSettings.Default.tolerate(UnknownPacketId(PacketType.PubAck, 7))")

    @Test
    fun aMalformedPacketCannotBeTolerated() = refused("fun f(v: MqttViolation) = MqttSettings.Default.tolerate(v)")
}
