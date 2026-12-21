package com.ditchoom.mqtt.wire.fuzz

import com.ditchoom.mqtt.v3_1_1.Mqtt311SeedCorpus
import com.ditchoom.mqtt.v3_1_1.V311Fixtures
import com.ditchoom.mqtt.v5.Mqtt5Samples
import com.ditchoom.mqtt.v5.Mqtt5SeedCorpus
import com.ditchoom.mqtt.v5.hex
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test

/**
 * Writes the fuzz targets' seed corpora from the parity tests' packets: for each server packet type, one input per packet
 * (the first byte's flags nibble, then the body: what [DecoderTargets.packet] expects). Run with
 * `FUZZ_SEED_DIR=mqtt-wire/src/jvmTest/resources/com/ditchoom/mqtt/wire/fuzz/DecoderFuzzTestInputs ./gradlew :mqtt-wire:jvmTest --tests '*SeedCorpusWriter'`;
 * without it, a no-op.
 */
class SeedCorpusWriter {
    private val v5Targets =
        mapOf(
            2 to listOf("v5ConnAck"),
            3 to listOf("v5Publish"),
            4 to listOf("v5PubAckFamily"),
            5 to listOf("v5PubAckFamily"),
            6 to listOf("v5PubAckFamily"),
            7 to listOf("v5PubAckFamily"),
            9 to listOf("v5SubAck"),
            11 to listOf("v5UnsubAck"),
            13 to listOf("v5PingResp"),
            14 to listOf("v5Disconnect"),
            15 to listOf("v5Auth"),
        )
    private val v311Targets =
        mapOf(
            2 to listOf("v311ConnAck"),
            3 to listOf("v311Publish"),
            4 to listOf("v311Acks"),
            5 to listOf("v311Acks"),
            6 to listOf("v311Acks"),
            7 to listOf("v311Acks"),
            11 to listOf("v311Acks"),
            9 to listOf("v311SubAck"),
            13 to listOf("v311PingResp"),
        )

    /** A whole packet as a target input: its flags nibble, then its body after the remaining length. */
    private fun input(packet: ByteArray): ByteArray {
        var at = 1
        while (packet[at].toInt() and 0x80 != 0) at++
        return byteArrayOf((packet[0].toInt() and 0x0F).toByte()) + packet.copyOfRange(at + 1, packet.size)
    }

    private fun write(
        dir: File,
        target: String,
        input: ByteArray,
    ) {
        if (input.size > 4096) return
        val name =
            MessageDigest
                .getInstance("SHA-1")
                .digest(input)
                .joinToString("") { "%02x".format(it) }
                .take(16)
        val out = File(dir, target)
        out.mkdirs()
        File(out, name).writeBytes(input)
    }

    @Test
    fun writeSeeds() {
        val dir = File(System.getenv("FUZZ_SEED_DIR") ?: return)
        val v5 = Mqtt5SeedCorpus.packets.map { hex(it) } + Mqtt5Samples.all()
        val v311 =
            Mqtt311SeedCorpus.hex.map {
                com.ditchoom.mqtt.v3_1_1
                    .hex(it)
            } + V311Fixtures.all().map { it.second }
        for (packet in v5) {
            if (packet.size < 2) continue
            val type = (packet[0].toInt() and 0xFF) ushr 4
            v5Targets[type]?.forEach { write(dir, it, input(packet)) }
        }
        for (packet in v311) {
            if (packet.size < 2) continue
            val type = (packet[0].toInt() and 0xFF) ushr 4
            v311Targets[type]?.forEach { write(dir, it, input(packet)) }
        }
    }
}
