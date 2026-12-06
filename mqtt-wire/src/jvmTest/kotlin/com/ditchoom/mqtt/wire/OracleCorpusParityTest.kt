package com.ditchoom.mqtt.wire

import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.v311.Mqtt311SeedCorpus
import com.ditchoom.mqtt.v5.Mqtt5Samples
import com.ditchoom.mqtt.v5.Mqtt5SeedCorpus
import com.ditchoom.mqtt.v5.bufferOf
import com.ditchoom.mqtt.v5.decodeAny
import com.ditchoom.mqtt.v5.encodeAny
import com.ditchoom.mqtt.v5.hex
import com.ditchoom.mqtt.v5.toHex
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The hand-written codecs' own fuzz corpora (mqtt-v5's Mqtt5FuzzTest, mqtt-v311's Mqtt311Fuzzer: the same seeds, the
 * same mutators, the same iteration counts) through both codecs, every packet type. Each input gets one outcome per
 * codec: the bytes it needs, its typed failure, or the canonical bytes of what it decoded. The outcomes must be equal,
 * with one allowed difference: both refuse, for different reasons. A decode against a refusal, or two different
 * decodes, fails the test. The allowed cases are counted and printed by type and failure pair.
 */
class OracleCorpusParityTest {
    private val iterations = 20_000

    @Test
    fun mqtt5MutatedCorpus() {
        val seeds = Mqtt5SeedCorpus.packets.map { hex(it) } + Mqtt5Samples.all().filter { it.size < 2048 }
        val tally = Tally("mqtt5 mutated corpus")
        for (seed in 0 until iterations) tally.compare(seed, mutate5(Random(seed), seeds), ::outcome5)
        tally.report()
        tally.assertDecodedSome()
    }

    @Test
    fun mqtt5RandomBytes() {
        val tally = Tally("mqtt5 random bytes")
        for (seed in 0 until iterations / 4) {
            val random = Random(seed + 1_000_000)
            tally.compare(seed + 1_000_000, random.nextBytes(random.nextInt(0, 64)), ::outcome5)
        }
        tally.report()
    }

    @Test
    fun mqtt311MutatedCorpus() {
        val seeds =
            Mqtt311SeedCorpus.hex.map {
                com.ditchoom.mqtt.v311
                    .hex(it)
            }
        val tally = Tally("mqtt311 mutated corpus")
        // Mqtt311FuzzTest's run (seed 311, 2,000), then four of Mqtt311LongFuzzTest's 10,000-input runs (seeds 1-4).
        for ((runSeed, n) in listOf(311L to 2_000) + (1L..4L).map { it to 10_000 }) {
            val random = Random(runSeed)
            repeat(
                n,
            ) { i -> tally.compare((runSeed * 100_000 + i).toInt(), mutate311(seeds[random.nextInt(seeds.size)], random), ::outcome311) }
        }
        tally.report()
        tally.assertDecodedSome()
    }

    private class Tally(
        val name: String,
    ) {
        val outcomes = sortedMapOf<String, Int>()
        val allowed = sortedMapOf<String, Int>()
        val mismatches = ArrayList<String>()

        fun compare(
            seed: Int,
            input: ByteArray,
            outcome: (ByteArray, Side) -> String,
        ) {
            val o = outcome(input, Side.Oracle)
            val g = outcome(input, Side.Generated)
            outcomes.merge(o.substringBefore(' '), 1, Int::plus)
            if (o == g) return
            if (o.startsWith("fail ") && g.startsWith("fail ")) {
                val type = if (input.isEmpty()) -1 else (input[0].toInt() and 0xFF) ushr 4
                allowed.merge("type $type: ${failureName(o)} / ${failureName(g)}", 1, Int::plus)
            } else {
                mismatches += "seed $seed ${input.toHex()}: oracle $o, generated $g"
            }
        }

        fun report() {
            println("$name: outcomes $outcomes; allowed (both refuse) ${allowed.values.sum()} = $allowed")
            if (mismatches.isNotEmpty()) fail("$name: ${mismatches.size} mismatches:\n" + mismatches.take(30).joinToString("\n"))
            assertTrue(outcomes.getOrDefault("fail", 0) > 0, "$name: $outcomes")
        }

        fun assertDecodedSome() = assertTrue(outcomes.getOrDefault("ok", 0) > 0, "$name: $outcomes")

        private fun failureName(outcome: String) = outcome.removePrefix("fail ").substringBefore('(')
    }

    private enum class Side { Oracle, Generated }

    /** need N, fail <typed failure>, or ok <the oracle's canonical bytes of what was decoded>. */
    private fun outcome5(
        bytes: ByteArray,
        side: Side,
    ): String =
        try {
            val peek =
                when (side) {
                    Side.Oracle -> MqttFrames.peek(bufferOf(bytes), ProtocolVersion.V5, LIMIT).fold({ it.totalBytes }, { -it })
                    Side.Generated -> Mqtt5Frames.peek(bufferOf(bytes), LIMIT).fold({ it.totalBytes }, { -it })
                }
            if (peek < 0) {
                "need ${-peek}"
            } else {
                val whole = bytes.copyOf(peek)
                val decoded =
                    when (side) {
                        Side.Oracle -> whole
                        Side.Generated -> Mqtt5ControlParityTest.generatedReencode(whole)
                    }
                "ok " + encodeAny(decodeAny(decoded)).toHex()
            }
        } catch (e: MqttDecodeException) {
            "fail ${e.failure}"
        }

    private fun outcome311(
        bytes: ByteArray,
        side: Side,
    ): String =
        try {
            val peek =
                when (side) {
                    Side.Oracle -> MqttFrames.peek(bufferOf(bytes), ProtocolVersion.V311, LIMIT).fold({ it.totalBytes }, { -it })
                    Side.Generated -> Mqtt311Frames.peek(bufferOf(bytes), LIMIT).fold({ it.totalBytes }, { -it })
                }
            if (peek < 0) {
                "need ${-peek}"
            } else {
                val whole = bytes.copyOf(peek)
                val decoded =
                    when (side) {
                        Side.Oracle -> whole
                        Side.Generated -> Mqtt311ParityTest.generatedReencode(whole)
                    }
                "ok " + Mqtt311ParityTest.oracleReencode(decoded).toHex()
            }
        } catch (e: MqttDecodeException) {
            "fail ${e.failure}"
        }

    /** Mqtt5FuzzTest's mutator, as it is there. */
    private fun mutate5(
        random: Random,
        seeds: List<ByteArray>,
    ): ByteArray {
        var b = seeds[random.nextInt(seeds.size)].copyOf()
        repeat(random.nextInt(1, 4)) {
            b =
                when (random.nextInt(7)) {
                    0 -> b.also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                    1 ->
                        b.also {
                            if (it.isNotEmpty()) {
                                it[random.nextInt(it.size)] =
                                    (it[random.nextInt(it.size)].toInt() xor (1 shl random.nextInt(8))).toByte()
                            }
                        }
                    2 -> if (b.isEmpty()) b else b.copyOf(random.nextInt(b.size))
                    3 -> {
                        val at = random.nextInt(b.size + 1)
                        b.copyOfRange(0, at) + byteArrayOf(random.nextInt(256).toByte()) + b.copyOfRange(at, b.size)
                    }
                    4 -> {
                        if (b.size < 2) {
                            b
                        } else {
                            val at = random.nextInt(b.size)
                            b.copyOfRange(0, at) + b.copyOfRange(at + 1, b.size)
                        }
                    }
                    5 -> b.also { if (it.size > 1) it[1] = (it.size - 2 + random.nextInt(-2, 3)).toByte() }
                    else -> b + seeds[random.nextInt(seeds.size)]
                }
        }
        return b
    }

    /** Mqtt311Fuzzer's mutator, as it is there. */
    private fun mutate311(
        seed: ByteArray,
        random: Random,
    ): ByteArray {
        var b = seed.copyOf()
        repeat(1 + random.nextInt(3)) {
            b =
                when (random.nextInt(6)) {
                    0 ->
                        b.also {
                            if (it.isNotEmpty()) {
                                val i = random.nextInt(it.size)
                                it[i] = (it[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                            }
                        }
                    1 -> b.also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                    2 -> b.copyOf(random.nextInt(b.size + 1))
                    3 -> {
                        val at = random.nextInt(b.size + 1)
                        val extra = ByteArray(1 + random.nextInt(4)) { random.nextInt(256).toByte() }
                        b.copyOfRange(0, at) + extra + b.copyOfRange(at, b.size)
                    }
                    4 -> b.also { if (it.size > 1) it[1] = (it[1] + random.nextInt(-3, 4)).toByte() }
                    else -> b.also { if (it.isNotEmpty()) it[0] = random.nextInt(256).toByte() }
                }
        }
        return b
    }
}
