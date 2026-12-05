package com.ditchoom.mqtt.v5

import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.ProtocolVersion
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** Hand-picked 5.0 packets the fuzzer mutates, beside every [Mqtt5Samples] packet. */
object Mqtt5SeedCorpus {
    val packets: List<String> =
        listOf(
            "10 19 00 04 4d 51 54 54 05 c2 00 0a 05 11 00 00 00 0a 00 01 63 00 01 75 00 01 70",
            "20 03 00 00 00",
            "20 08 00 00 05 27 00 00 01 00",
            "30 08 00 03 61 2f 62 00 68 69",
            "30 09 00 01 61 04 0b 01 0b 02 68",
            "30 08 00 00 03 23 00 07 78 79",
            "32 0a 00 01 61 00 05 02 01 01 68 69",
            "40 02 00 01",
            "40 03 00 01 10",
            "40 0e 00 01 00 0a 26 00 00 00 00 26 00 00 00 00",
            "50 03 00 05 97",
            "62 03 00 05 92",
            "70 02 00 05",
            "82 07 00 0a 00 00 01 61 05",
            "82 0a 00 0a 03 0b 80 01 00 01 61 2d",
            "90 04 00 0a 00 01",
            "a2 06 00 0a 00 00 01 61",
            "b0 04 00 0a 00 11",
            "c0 00",
            "d0 00",
            "e0 00",
            "e0 01 04",
            "f0 00",
            "f0 0a 18 08 15 00 01 4d 16 00 01 64",
        )
}

class Mqtt5FuzzTest {
    private val iterations = 20_000

    @Test
    fun seedCorpusDecodesCanonically() {
        for (p in Mqtt5SeedCorpus.packets) assertCanonical(hex(p))
    }

    @Test
    fun mutatedPacketsNeedMoreDecodeStablyOrFailTyped() {
        val seeds = Mqtt5SeedCorpus.packets.map { hex(it) } + Mqtt5Samples.all().filter { it.size < 2048 }
        var needs = 0
        var decoded = 0
        var refused = 0
        for (seed in 0 until iterations) {
            val random = Random(seed)
            val input = mutate(random, seeds)
            when (check(seed, input)) {
                Outcome.NeedAtLeast -> needs++
                Outcome.Decoded -> decoded++
                Outcome.Refused -> refused++
            }
        }
        assertTrue(decoded > iterations / 50, "decoded $decoded, refused $refused, needs $needs")
        assertTrue(refused > iterations / 10, "decoded $decoded, refused $refused, needs $needs")
        assertTrue(needs > 0, "decoded $decoded, refused $refused, needs $needs")
    }

    @Test
    fun randomBytes() {
        for (seed in 0 until iterations / 4) {
            val random = Random(seed + 1_000_000)
            val bytes = random.nextBytes(random.nextInt(0, 64))
            check(seed + 1_000_000, bytes)
        }
    }

    private enum class Outcome { NeedAtLeast, Decoded, Refused }

    private fun check(
        seed: Int,
        bytes: ByteArray,
    ): Outcome {
        val input = bufferOf(bytes)
        try {
            val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { null }) ?: return Outcome.NeedAtLeast
            val packet = decodeAt(input, frame)
            if (input.position() != 0) fail("seed $seed moved the position: ${bytes.toHex()}")
            val once = encodeAny(packet)
            val twice = encodeAny(decodeAny(once))
            if (!once.contentEquals(twice)) fail("seed $seed unstable: ${bytes.toHex()} -> ${once.toHex()} -> ${twice.toHex()}")
            return Outcome.Decoded
        } catch (e: MqttDecodeException) {
            return Outcome.Refused
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            fail("seed $seed threw $e for ${bytes.toHex()}", e)
        }
    }

    private fun mutate(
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
}
