package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.BadAddress
import com.ditchoom.mqtt.client.BadMqttAddress
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.MqttAddress
import com.ditchoom.mqtt.client.MqttConnection
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.connectMqtt
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.SessionState
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A client opened with the text of an address, over the operating system's sockets on the loopback. */
internal class ByAddressOverTheOperatingSystemTests {
    private fun withBroker(body: suspend (broker: MiniBroker, port: Port, owner: ConnectionScope) -> Unit): TestResult =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                val config = TransportConfig.Default
                val broker = MiniBroker()
                val bound = CompletableDeferred<Port>()
                val serving =
                    launch {
                        val served =
                            bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext, config = config) {
                                bound.complete(port)
                                serve { broker.serve(TcpWire(this)) }
                            }
                        // A bind that fails says so here; whoever waits for the port would wait for ever.
                        served.fold({ }, { bound.completeExceptionally(AssertionError("not bound: $it")) })
                    }
                body(broker, bound.await(), ConnectionScope(this, config))
                serving.cancel()
            }
        }

    private fun connect(id: String) = Mqtt311Connect(id).withKeepAlive(KeepAlive.seconds(0))

    @Test
    fun aClientIsOpenedByTheTextOfAnMqttAddressAndPublishes() =
        withBroker { broker, port, owner ->
            val mqtt = owner.connectMqtt("mqtt://127.0.0.1:$port", connect("by-text")).fold({ it }, { error("not opened: $it") })
            mqtt.connection.first { it is MqttConnection.Connected }
            val acked = mqtt.publish(TopicName.of("by/text"), "hello".toReadBuffer(), Confirmed.AtLeastOnce)
            assertIs<PublishResult.Acked>(acked)
            assertEquals(listOf("by-text" to false), broker.connects.map { it.first to it.second }.take(1))
            mqtt.close()
            mqtt.state.first { it is SessionState.Closed }
        }

    @Test
    fun theSchemeMayBeInCapitalsAndAnAddressOfItsOwnIsTheSameAsItsText() =
        withBroker { broker, port, owner ->
            val typed = MqttAddress.plain(Dial("127.0.0.1", port))
            val first = owner.connectMqtt(typed, connect("typed")).fold({ it }, { error("not opened: $it") })
            val second = owner.connectMqtt("MQTT://127.0.0.1:$port", connect("capitals")).fold({ it }, { error("not opened: $it") })
            first.connection.first { it is MqttConnection.Connected }
            second.connection.first { it is MqttConnection.Connected }
            assertEquals(setOf("typed", "capitals"), broker.connects.map { it.first }.toSet())
            first.close()
            second.close()
            first.state.first { it is SessionState.Closed }
            second.state.first { it is SessionState.Closed }
        }

    @Test
    fun aTextThatIsNoAddressOpensNothingAndSaysWhy() =
        withBroker { broker, port, owner ->
            for (
            (text, why) in
            listOf(
                "tcp://127.0.0.1:$port" to "unknown scheme",
                "mqtt://user:secret@127.0.0.1:$port" to "login",
                "mqtt://127.0.0.1:$port/path" to "path",
                "127.0.0.1:$port" to "no scheme",
            )
            ) {
                val failure = owner.connectMqtt(text, connect("never")).fold({ error("opened for $text ($why)") }, { it })
                val bad = assertIs<BadAddress>(failure, text)
                assertIs<BadMqttAddress>(bad.why)
                assertEquals(false, "secret" in bad.toString(), "no password in $bad")
            }
            assertEquals(emptyList(), broker.connects, "nothing was dialled")
        }
}
