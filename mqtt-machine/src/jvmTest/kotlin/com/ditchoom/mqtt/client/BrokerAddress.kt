package com.ditchoom.mqtt.client

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.fail

/**
 * The real broker the broker tests run against: `-PmqttBroker=host:port` (the build passes it on as `mqtt.broker`). Without one a local
 * run SKIPS the test, visibly (JUnit reports it as skipped, with the reason), and a CI run (`CI` is set) FAILS: a CI that lost its
 * broker must not go green with tests that did not run.
 */
internal object BrokerAddress {
    private val address: Pair<String, Int>? =
        System.getProperty("mqtt.broker")?.let {
            val at = it.lastIndexOf(':')
            it.substring(0, at).removePrefix("[").removeSuffix("]") to it.substring(at + 1).toInt()
        }

    /** The broker's host and port; or, without one, a skipped test (locally) or a failed one (on CI). */
    fun required(test: String): Pair<String, Int> {
        address?.let { return it }
        val why = "$test needs a broker: -PmqttBroker=host:port"
        if (System.getenv("CI") != null) fail(why)
        assumeTrue(false, why)
        error("unreachable: the assumption above skips the test")
    }
}
