@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.conformance.MqttProvoker
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.testkit.RecordingObserver
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.testkit.net.violatingServer
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What an app test writes against a typed misbehaving broker on a `FakeNetwork`: the strict client ends the session
 * with the violation, the tolerant one carries on and its observer is told. Virtual time, no sockets.
 */
class ViolatingBrokerTest {
    private val kit = MqttProvoker(V311)

    /** The broker answers CONNECT with CONNACK, then the client's PUBLISH with the leaf's bytes (a QoS 1 PUBLISH is packet id 1). */
    private fun broker(
        net: FakeNetwork,
        config: TransportConfig,
        leaf: MqttViolation,
    ) = net.violatingServer(
        "broker.test",
        Port(1883),
        config,
        kit,
        leaf,
        replies = listOf(listOf(V311.connAck(SessionPresent.Absent, 0xFFFF))),
    )

    /** The client, opened on [owner] as an app opens it: over the fake network's TCP transport. */
    private suspend fun TestScope.client(
        owner: ConnectionScope,
        net: FakeNetwork,
        config: TransportConfig,
        settings: MqttSettings,
    ): Mqtt<*> =
        owner
            .connectMqtt(
                net.transport(Dial("broker.test", Port(1883)), ClientTls.Plaintext, config = config),
                Mqtt311Connect("app").withKeepAlive(KeepAlive.seconds(0)),
                settings.withReconnect(Reconnect.Never),
                pump = StandardTestDispatcher(testScheduler),
            ).fold({ it }, { error("refused: $it") })

    @Test
    fun strictClientEndsTheSessionWithTheViolation() =
        runTest {
            val net = FakeNetwork(this)
            val config = net.config()
            val owner = ConnectionScope(backgroundScope, config)
            broker(net, config, UnknownPacketId(com.ditchoom.mqtt.PacketType.PubAck, 7))
            val mqtt = client(owner, net, config, MqttSettings.Default)
            val published = async { mqtt.publish(TopicName.of("a/b"), "x".toReadBuffer(), Confirmed.AtLeastOnce) }
            runCurrent()
            advanceTimeBy(5.seconds)
            val closed = mqtt.state.first { it is SessionState.Closed } as SessionState.Closed
            assertIs<UnknownPacketId>(closed.last)
            published.cancel()
        }

    @Test
    fun tolerantClientCarriesOnAndTheObserverIsTold() =
        runTest {
            val net = FakeNetwork(this)
            val config = net.config()
            val owner = ConnectionScope(backgroundScope, config)
            broker(net, config, LateDuplicateAck)
            val seen = RecordingObserver()
            val mqtt = client(owner, net, config, MqttSettings.Default.tolerate(LateDuplicateAck).withObserver(seen))
            val published = async { mqtt.publish(TopicName.of("a/b"), "x".toReadBuffer(), Confirmed.AtLeastOnce) }
            runCurrent()
            advanceTimeBy(5.seconds)
            assertTrue(published.isCompleted, "the first PUBACK settled the publish")
            // The observer drains on its own thread, in real time.
            withContext(Dispatchers.Default) {
                var spins = 0
                while (seen.tolerated.isEmpty() && spins++ < 50_000_000) yield()
            }
            val fact = seen.tolerated.single()
            assertEquals(LateDuplicateAck, fact.rule as Violation)
            assertEquals("PubAck id 1", fact.detail.toString())
            assertTrue(mqtt.state.value !is SessionState.Closed, "the session is still up")
        }
}
