package com.ditchoom.mqtt.v3_1_1

import kotlin.test.Test

/** `-PfuzzIterations=N` runs the fuzzer N more times with a seed per run of 10 000. */
class Mqtt311LongFuzzTest {
    @Test
    fun longRunWhenAsked() {
        val iterations = System.getProperty("fuzzIterations")?.toIntOrNull() ?: return
        var left = iterations
        var seed = 1L
        while (left > 0) {
            val n = minOf(left, 10_000)
            Mqtt311Fuzzer.run(seed++, n)
            left -= n
        }
    }
}
