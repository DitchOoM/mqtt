package com.ditchoom.mqtt

import com.ditchoom.address.Dial
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.SessionState
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * The client against a real broker over TCP (mosquitto 2 in Docker), MQTT 3.1.1 and 5.0: subscribe, publish at each
 * QoS to the client's own subscription, receive all three with in-order acknowledgement, a handler failure acknowledged
 * with a failure, then close. Opt-in: `-PmqttBroker=host:port`; skipped (and says so) without it.
 */
class BrokerEndToEndTest {
    private val broker: Pair<String, Int>? =
        System.getProperty("mqtt.broker")?.let {
            val at = it.lastIndexOf(':')
            it.substring(0, at).removePrefix("[").removeSuffix("]") to it.substring(at + 1).toInt()
        }

    private fun run(
        version: String,
        connect: suspend ConnectionScope.(id: String) -> Outcome<Mqtt>,
    ) {
        if (broker == null) {
            println("SKIPPED BrokerEndToEndTest $version: no -PmqttBroker=host:port")
            return
        }
        val id = "e2e-$version-${System.nanoTime()}"
        runBlocking(Dispatchers.Default) {
            withTimeout(30.seconds) {
                connectionScope {
                    val mqtt = connect(id).fold({ it }, { error("not opened: $it") })
                    mqtt.state.first { it is SessionState.Live }
                    val sub =
                        mqtt
                            .subscribe(
                                MqttSubscribe(TopicFilter.of("$id/#"), QoS.ExactlyOnce),
                            ).fold({ it }, { error("refused: $it") })
                    val got = ArrayList<String>()
                    val failures = ArrayList<HandlerFailure>()
                    val watching = launch { mqtt.handlerFailures.collect { failures += it } }
                    val receiving =
                        launch {
                            sub.readEach {
                                val text = it.payload.readText(it.payload.remaining(), Charset.UTF8)
                                synchronized(got) { got += "${it.topic.toString().removePrefix("$id/")}:$text@${it.qos}" }
                                if (text == "fail") throw IllegalStateException("handler failure on purpose")
                            }
                        }
                    val q0 = mqtt.publish(TopicName.of("$id/a"), "zero".toReadBuffer(), QoS.AtMostOnce)
                    val q1 = mqtt.publish(TopicName.of("$id/b"), "one".toReadBuffer(), QoS.AtLeastOnce)
                    val q2 = mqtt.publish(TopicName.of("$id/c"), "two".toReadBuffer(), QoS.ExactlyOnce)
                    val bad =
                        mqtt.publish(
                            TopicName.of("$id/d"),
                            "fail".toReadBuffer(),
                            QoS.AtLeastOnce,
                            Retain.NotRetained,
                            PublishState.Acked,
                        )
                    assertSame(PublishState.Written, q0.fold({ it.milestone }, { error("$it") }))
                    assertSame(PublishState.Acked, q1.fold({ it.milestone }, { error("$it") }))
                    assertSame(PublishState.Completed, q2.fold({ it.milestone }, { error("$it") }))
                    assertSame(PublishState.Acked, bad.fold({ it.milestone }, { error("$it") }))
                    while (synchronized(got) { got.size } < 4 || failures.isEmpty()) kotlinx.coroutines.delay(10)
                    assertEquals(
                        listOf("a:zero@AtMostOnce", "b:one@AtLeastOnce", "c:two@ExactlyOnce", "d:fail@AtLeastOnce"),
                        synchronized(got) { got.sorted() },
                    )
                    assertIs<HandlerFailure.Threw>(failures.single())
                    // Every inbound QoS 1/2 message was acknowledged (one with a failure): nothing is held.
                    while (!mqtt.delivery({ true }, { _, _ -> false })) kotlinx.coroutines.delay(10)
                    mqtt.close()
                    val closed = mqtt.state.first { it is SessionState.Closed } as SessionState.Closed
                    assertSame(End.WeFinished, closed.last)
                    receiving.join()
                    watching.cancel()
                    println("E2E $version against ${broker.first}:${broker.second}: OK ($got)")
                }
            }
        }
    }

    private fun transport() = TcpConnection.transport(Dial(broker!!.first, broker.second), TransportConfig.Default)

    @Test
    fun mqtt311() = run("311") { connectMqtt(transport(), Mqtt311Connect(it).withKeepAlive(KeepAlive.seconds(30))) }

    @Test
    fun mqtt5() = run("5") { connectMqtt5(transport(), Mqtt5Connect(it).withKeepAlive(KeepAlive.seconds(30))) }
}
