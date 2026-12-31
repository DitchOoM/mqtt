@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.transports

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.BrokerSession
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.Mqtt
import com.ditchoom.mqtt.client.MqttConnection
import com.ditchoom.mqtt.client.MqttSettings
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.Qos0PublishResult
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.connectMqtt
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a transport test stands on: a broker that a client reaches through [transport], and the owner the client is opened on. The tests
 * below are written once against this; a network supplies it. TCP does today (the fake network's, the operating system's). WebSocket, a QUIC
 * stream and a WebTransport stream supply it the same way: a [Transport] to the broker, and the broker handling the byte connection that
 * the far side accepts. Nothing in the tests names the carrier.
 */
internal class Bed(
    val broker: MiniBroker,
    val owner: ConnectionScope,
    /** A new transport to the broker: one for each client, as an app makes it. */
    val transport: () -> Transport,
    /** The scope the test's own helper coroutines run in. */
    val scope: CoroutineScope,
    /** Where the client's work runs: the test's own dispatcher on a network of virtual time, the default one on real sockets. */
    val pump: CoroutineDispatcher = Dispatchers.Default,
)

/** A network that can carry [Bed]. */
internal interface Ground {
    fun test(body: suspend Bed.() -> Unit): TestResult
}

/**
 * The client's whole life over one carrier: connect, publish at the three QoS, subscribe, resume a session, the server closing the link
 * and the link being lost. The carrier is the only thing a subclass chooses.
 */
internal abstract class TransportSetTests(
    private val ground: Ground,
) {
    private fun connect(
        id: String,
        clean: Boolean,
    ) = Mqtt311Connect(id)
        .withKeepAlive(KeepAlive.seconds(0))
        .withSessionPolicy(if (clean) SessionPolicy.AlwaysClean else SessionPolicy.AlwaysResume)

    private suspend fun Bed.open(
        id: String,
        clean: Boolean = true,
        settings: MqttSettings = MqttSettings.Default,
    ): Mqtt<*> = owner.connectMqtt(transport(), connect(id, clean), settings, pump = pump).fold({ it }, { error("not opened: $it") })

    private suspend fun Mqtt<*>.live(): BrokerSession =
        assertIs<MqttConnection.Connected>(connection.first { it is MqttConnection.Connected }).session

    /** Waits for [condition]; when it does not come, the failure says what the client and the broker were doing. */
    private suspend fun Bed.until(
        mqtt: Mqtt<*>? = null,
        condition: () -> Boolean,
    ) {
        try {
            withTimeout(30.seconds) { while (!condition()) delay(10) }
        } catch (late: TimeoutCancellationException) {
            throw AssertionError(
                "not by 30 s: client ${mqtt?.state?.value} / ${mqtt?.connection?.value}, broker ${broker.connects} links=${broker.links}",
                late,
            )
        }
    }

    @Test
    fun connects() =
        ground.test {
            val mqtt = open("connects")
            mqtt.live()
            assertEquals(listOf("connects" to false), broker.connects)
            mqtt.close()
            mqtt.state.first { it is SessionState.Closed }
        }

    @Test
    fun publishesAtTheThreeQosAndHearsThemBack() =
        ground.test {
            val mqtt = open("publishes")
            val got = ArrayList<String>()
            val result =
                mqtt.subscribe(TopicFilter.of("t/#"), QoS.ExactlyOnce) {
                    coroutineScope {
                        val reading =
                            launch {
                                readEach {
                                    got += "${it.payload.readText(it.payload.remaining(), Charset.UTF8)}@${it.qos}"
                                }
                            }
                        assertEquals(Qos0PublishResult.Sent, mqtt.publishAtMostOnce(TopicName.of("t/a"), "zero".toReadBuffer()))
                        assertIs<PublishResult.Acked>(mqtt.publish(TopicName.of("t/b"), "one".toReadBuffer(), Confirmed.AtLeastOnce))
                        assertIs<PublishResult.Acked>(mqtt.publish(TopicName.of("t/c"), "two".toReadBuffer(), Confirmed.ExactlyOnce))
                        until { got.size == 3 }
                        reading.cancel()
                    }
                }
            assertIs<SubscribeResult.Acked<Unit>>(result)
            assertEquals(listOf("zero@AtMostOnce", "one@AtLeastOnce", "two@ExactlyOnce"), got)
            assertEquals(listOf("t/a:zero@0", "t/b:one@1", "t/c:two@2"), broker.taken)
            mqtt.close()
        }

    @Test
    fun aKeptSessionComesBackWithWhatWaited() =
        ground.test {
            val mqtt = open("resumes", clean = false)
            assertEquals(BrokerSession.Fresh, mqtt.live())
            val got = ArrayList<String>()
            val result =
                mqtt.subscribe(TopicFilter.of("kept/#"), QoS.AtLeastOnce) {
                    coroutineScope {
                        val reading = launch { readEach { got += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
                        // The link is lost, and a message is routed to the session while it is away.
                        broker.cutLinks(whileAway = Triple("kept/x", "waited", 1))
                        until { broker.connects.size == 2 }
                        assertEquals("resumes" to true, broker.connects.last(), "the broker kept the session")
                        until { got.isNotEmpty() }
                        reading.cancel()
                    }
                }
            assertIs<SubscribeResult.Acked<Unit>>(result)
            assertEquals(BrokerSession.Kept, mqtt.live())
            assertEquals(listOf("waited"), got)
            mqtt.close()
        }

    @Test
    fun theServerClosesTheLinkAndTheClientComesBack() =
        ground.test {
            val mqtt = open("closed")
            mqtt.live()
            broker.closeLinks()
            until(mqtt) { broker.connects.size == 2 }
            mqtt.live()
            assertIs<PublishResult.Acked>(mqtt.publish(TopicName.of("after/close"), "x".toReadBuffer(), Confirmed.AtLeastOnce))
            mqtt.close()
        }

    @Test
    fun theLinkIsLostAndThePublishIsNotLost() =
        ground.test {
            val mqtt = open("lost")
            mqtt.live()
            broker.cutLinks()
            // The client has seen the link go: a publish before that is written to a dead link, and ends as SentNoAck, rightly.
            mqtt.connection.first { it is MqttConnection.NotConnected }
            val result = mqtt.publish(TopicName.of("after/cut"), "y".toReadBuffer(), Confirmed.AtLeastOnce)
            assertIs<PublishResult.Acked>(result)
            assertTrue(broker.connects.size >= 2, "the client dialled again")
            assertTrue("after/cut:y@1" in broker.taken)
            mqtt.close()
        }
}
