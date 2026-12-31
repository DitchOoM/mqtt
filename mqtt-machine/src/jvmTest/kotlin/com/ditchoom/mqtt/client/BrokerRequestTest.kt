package com.ditchoom.mqtt.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Request and response (5.0 §4.10) between two clients of a real broker. Skipped, visibly, without one ([BrokerAddress]). */
class BrokerRequestTest {
    private val broker = BrokerAddress.required("BrokerRequestTest")
    private val run = "rr-${System.nanoTime()}"

    private suspend fun ConnectionScope.client(name: String): Mqtt5<*> =
        connectMqtt5(
            TcpConnection.transport(Dial(broker.first, broker.second), ClientTls.Plaintext, config = TransportConfig.Default),
            Mqtt5Connect("$run-$name").withKeepAlive(KeepAlive.seconds(30)),
        ).fold({ it }, { error("not opened: $it") })

    private fun test(block: suspend CoroutineScope.(ConnectionScope) -> Unit) =
        runBlocking(Dispatchers.Default) { withTimeout(30.seconds) { connectionScope { coroutineScope { block(this@connectionScope) } } } }

    @Test
    fun aResponderAnswersManyRequestsAtOnceEachWithItsOwn() =
        test { owner ->
            val asker = owner.client("asker")
            val responder = owner.client("responder")
            val listening = CompletableDeferred<Unit>()
            val responding =
                launch {
                    responder.subscribe(TopicFilter.of("$run/double"), QoS.AtLeastOnce) {
                        listening.complete(Unit)
                        readEach { message ->
                            val asked = assertIs<ReceivedRequest.Answerable>(responder.requestOf(message))
                            val twice = RequestRig.text(message.payload).toInt() * 2
                            launch { assertIs<RespondResult.Acked>(asked.respond("$twice".toReadBuffer(), Confirmed.AtLeastOnce)) }
                        }
                    }
                }
            listening.await()
            val answers =
                (1..50)
                    .map { n ->
                        async {
                            val qos = if (n % 2 == 0) Confirmed.AtLeastOnce else Confirmed.ExactlyOnce
                            asker.request(TopicName.of("$run/double"), "$n".toReadBuffer(), qos) { RequestRig.text(it).toInt() }
                        }
                    }.awaitAll()
            assertEquals((1..50).map { it * 2 }, answers.map { assertIs<RequestResult.Response<Int>>(it).value })
            assertEquals(0, asker.strayResponses)
            responding.cancel()
        }

    /** Mosquitto says 0x10 for a PUBLISH nobody is subscribed to. */
    @Test
    fun nobodySubscribedIsToldByTheBroker() =
        test { owner ->
            val asker = owner.client("lonely")
            val answer = asker.request(TopicName.of("$run/nobody"), "?".toReadBuffer(), Confirmed.AtLeastOnce) { RequestRig.text(it) }
            assertSame(RequestResult.NoMatchingSubscribers, answer)
        }
}
