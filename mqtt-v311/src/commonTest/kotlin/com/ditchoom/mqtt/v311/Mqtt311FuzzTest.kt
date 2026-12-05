package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.core.MqttDecodeException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Mutates the seed corpus with a fixed-seed generator. Whatever the bytes, decoding must answer
 * "need more", decode (and then re-encode to bytes that decode to the same bytes again), or throw
 * [MqttDecodeException]. Any other throwable is a codec bug.
 */
class Mqtt311FuzzTest {
    @Test
    fun mutatedCorpusOnlyFailsTyped() {
        val outcomes = Mqtt311Fuzzer.run(seed = 311L, iterations = 2_000)
        assertTrue(outcomes.decoded > 0 && outcomes.refused > 0 && outcomes.needMore > 0, "$outcomes")
    }
}

object Mqtt311Fuzzer {
    data class Outcomes(
        var decoded: Int = 0,
        var refused: Int = 0,
        var needMore: Int = 0,
    )

    private val seeds: List<ByteArray> = Mqtt311SeedCorpus.hex.map { hex(it) }

    fun run(
        seed: Long,
        iterations: Int,
    ): Outcomes {
        val random = Random(seed)
        val outcomes = Outcomes()
        repeat(iterations) { i ->
            val input = mutate(seeds[random.nextInt(seeds.size)], random)
            try {
                check(input, outcomes)
            } catch (e: Throwable) {
                fail("seed=$seed iteration=$i input=${input.toHex()} threw ${e::class.simpleName}: $e", e)
            }
        }
        return outcomes
    }

    private fun check(
        input: ByteArray,
        outcomes: Outcomes,
    ) {
        val first =
            try {
                val buffer = bufferOf(input)
                if (peek(buffer).need() > 0) {
                    outcomes.needMore++
                    return
                }
                reencodeNext(buffer)
            } catch (e: MqttDecodeException) {
                outcomes.refused++
                return
            }
        outcomes.decoded++
        val second = reencode(first)
        assertBytes(first, second, "re-encode is stable")
    }

    private fun mutate(
        seed: ByteArray,
        random: Random,
    ): ByteArray {
        var b = seed.copyOf()
        repeat(1 + random.nextInt(3)) {
            b =
                when (random.nextInt(6)) {
                    0 -> b.also { if (it.isNotEmpty()) flipBit(it, random) }
                    1 -> b.also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                    2 -> b.copyOf(random.nextInt(b.size + 1))
                    3 -> insert(b, random)
                    4 -> b.also { if (it.size > 1) it[1] = (it[1] + random.nextInt(-3, 4)).toByte() }
                    else -> b.also { if (it.isNotEmpty()) it[0] = random.nextInt(256).toByte() }
                }
        }
        return b
    }

    private fun flipBit(
        b: ByteArray,
        random: Random,
    ) {
        val i = random.nextInt(b.size)
        b[i] = (b[i].toInt() xor (1 shl random.nextInt(8))).toByte()
    }

    private fun insert(
        b: ByteArray,
        random: Random,
    ): ByteArray {
        val at = random.nextInt(b.size + 1)
        val extra = ByteArray(1 + random.nextInt(4)) { random.nextInt(256).toByte() }
        return b.copyOfRange(0, at) + extra + b.copyOfRange(at, b.size)
    }
}
