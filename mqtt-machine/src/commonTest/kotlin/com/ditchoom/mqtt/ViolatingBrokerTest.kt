package com.ditchoom.mqtt

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.conformance.MqttProvoker
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.machine.V311
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.testkit.RecordingObserver
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.violatingServer
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
    ) = net.violatingServer("broker.test", 1883, config, kit, leaf, replies = listOf(listOf(V311.connAck(SessionPresent.Absent, 0xFFFF))))

    private fun client(
        config: TransportConfig,
        settings: MqttSettings,
    ) = Mqtt(
        ClientSocket.transport("broker.test", 1883, config),
        Mqtt311Connect("app").withKeepAlive(KeepAlive.seconds(0)),
        settings.withReconnect(Reconnect.Never),
    )

    @Test
    fun strictClientEndsTheSessionWithTheViolation() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default.withNetwork(net)
            broker(net, config, UnknownPacketId(com.ditchoom.mqtt.core.PacketType.PubAck, 7))
            val mqtt = client(config, MqttSettings.Default)
            val closed = async { mqtt.run() }
            val published = async { mqtt.publish(TopicName.of("a/b"), "x".toReadBuffer(), QoS.AtLeastOnce) }
            runCurrent()
            advanceTimeBy(5.seconds)
            val last = closed.await().last
            assertIs<UnknownPacketId>(last)
            published.cancel()
        }

    @Test
    fun tolerantClientCarriesOnAndTheObserverIsTold() =
        runTest {
            val net = FakeNetwork(this)
            val config = TransportConfig.Default.withNetwork(net)
            broker(net, config, LateDuplicateAck)
            val seen = RecordingObserver()
            val mqtt = client(config, MqttSettings.Default.tolerate(LateDuplicateAck).withObserver(seen))
            val closed = async { mqtt.run() }
            val published = async { mqtt.publish(TopicName.of("a/b"), "x".toReadBuffer(), QoS.AtLeastOnce) }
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
            assertEquals("PubAck id 1", fact.detail)
            assertTrue(!closed.isCompleted, "the session is still up")
            closed.cancel()
        }
}
