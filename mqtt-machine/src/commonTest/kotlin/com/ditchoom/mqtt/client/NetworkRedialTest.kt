package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.mqtt.v3_1_1.Mqtt311Connect
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ScriptedNetworkMonitor
import com.ditchoom.network.networkMonitorScript
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.network.withNetworkMonitor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * An MQTT client that reconnects, over a transport whose config carries `withNetworkMonitor()`: when the network comes back it
 * dials at once, not when its backoff says. Virtual time, a scripted monitor, no sockets.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkRedialTest {
    private val wifi = NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1), InternetAccess.Observed.Confirmed)
    private val cellular = NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2), InternetAccess.Observed.Confirmed)

    private class TestClock(
        private val scheduler: TestCoroutineScheduler,
    ) : Clock {
        override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000L)

        override suspend fun sleepUntil(time: Nanos) {
            val ms = (time.raw - now().raw + 999_999L) / 1_000_000L
            if (ms > 0) delay(ms)
        }
    }

    /**
     * A network that refuses every dial; it waits to dial again as a socket transport built with [config] does, on the
     * config's redial hints (socket 5.0: the network monitor rides the config).
     */
    private class Unreachable(
        override val clock: TestClock,
        private val config: TransportConfig,
    ) : Transport {
        override val memory: BufferFactory get() = config.bufferFactory

        val dialsAt = ArrayList<Long>()

        override suspend fun run(session: Driven): Failure {
            dialsAt += clock.now().raw / 1_000_000L
            return End.Lost(LossKind.Other)
        }

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) = config.redialHints.idle(clock, until, redial)
    }

    @Test
    fun theNetworkComingBackRedialsAtOnceNotAtTheBackoff() =
        runTest {
            val monitor = ScriptedNetworkMonitor(networkMonitorScript(initialState = wifi) { after(5.seconds) { state(cellular) } })
            monitor.playIn(backgroundScope)
            val inner = Unreachable(TestClock(testScheduler), TransportConfig.Default.withNetworkMonitor { monitor })
            val slow =
                MqttSettings.Default.withReconnect(
                    Reconnect.with { _, _, now ->
                        ReconnectDecision.retryAt(
                            Nanos(
                                now.raw + 30_000_000_000L,
                            ),
                        )
                    },
                )
            val owner = TestOwner(this, inner.clock)
            owner.start(Mqtt(inner, Mqtt311Connect("net"), slow))
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(5_000L, inner.dialsAt.first { it > 0 }, "the path changed at 5 s, the plan said 30 s")
        }

    @Test
    fun withoutAMonitorTheClientWaitsOutItsBackoff() =
        runTest {
            val inner = Unreachable(TestClock(testScheduler), TransportConfig.Default)
            val slow =
                MqttSettings.Default.withReconnect(
                    Reconnect.with { _, _, now ->
                        ReconnectDecision.retryAt(
                            Nanos(
                                now.raw + 30_000_000_000L,
                            ),
                        )
                    },
                )
            val owner = TestOwner(this, inner.clock)
            owner.start(Mqtt(inner, Mqtt311Connect("net"), slow))
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(listOf(0L), inner.dialsAt, "no hint: nothing before the plan's 30 s")
        }
}
