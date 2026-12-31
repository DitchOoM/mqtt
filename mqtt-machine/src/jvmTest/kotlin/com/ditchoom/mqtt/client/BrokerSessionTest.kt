package com.ditchoom.mqtt.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.Wire5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Will
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Will
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.WillProperties
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.SessionState
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The session rules of docs/core-concepts/sessions against a real broker: opt-in, as [BrokerEndToEndTest]. */
class BrokerSessionTest {
    private fun against(
        name: String,
        block: suspend (id: String) -> Unit,
    ) {
        BrokerAddress.required("BrokerSessionTest $name")
        runBlocking(Dispatchers.Default) { block("$name-${System.nanoTime()}") }
    }

    private val broker: Pair<String, Int> get() = BrokerAddress.required("BrokerSessionTest")

    private fun transport(to: Pair<String, Int> = broker) =
        TcpConnection.transport(Dial(to.first, to.second), ClientTls.Plaintext, config = TransportConfig.Default)

    /** One client on an owner of its own; what the observer was told of its session. */
    private inner class Client(
        private val open: suspend ConnectionScope.(MqttSettings) -> Outcome<Mqtt<*>, Failure>,
    ) {
        private val told = CompletableDeferred<ForgetOutcome>()
        private val settings =
            MqttSettings.Default
                .withReconnect(Reconnect.Never)
                .withObserver(Observer { if (it is MqttSessionLeft) told.complete(it.outcome) })

        suspend fun session(
            how: Shutdown,
            use: suspend (Mqtt<*>) -> Unit = {},
        ): BrokerSession {
            var seen: BrokerSession? = null
            connectionScope {
                val mqtt = open(settings).fold({ it }, { error("not opened: $it") })
                seen = assertIs<MqttConnection.Connected>(mqtt.connection.first { it is MqttConnection.Connected }).session
                use(mqtt)
                shutdown(how)
            }
            return seen!!
        }

        suspend fun told(): ForgetOutcome = told.await()
    }

    private fun v311(
        id: String,
        connect: (Mqtt311Connect) -> Mqtt311Connect = { it },
    ) = Client { connectMqtt(transport(), connect(Mqtt311Connect(id)), it) }

    private fun v5(id: String) = Client { connectMqtt5(transport(), Mqtt5Connect(id), it) }

    /** What the broker holds of [id] now, as a client that resumes sees it; it leaves the session there. */
    private suspend fun held(id: String): BrokerSession =
        v311(id) { it.withSessionPolicy(SessionPolicy.AlwaysResume) }.session(Shutdown.Graceful(MqttSettings.Default.closeWithin))

    private val graceful = Shutdown.Graceful(MqttSettings.Default.closeWithin)

    /** 3.1.1 sections 3.1.2.4 and 3.2.2.2: a session left behind is wiped within one connect, and close leaves none. */
    @Test
    fun the311DefaultWipesWhatAnEarlierProcessLeftAndCloseLeavesNothing() =
        against("wipe") { id ->
            held(id)
            assertEquals(BrokerSession.Kept, held(id), "the broker keeps it")
            val client = v311(id)
            assertEquals(BrokerSession.Fresh, client.session(graceful), "wiped, with no reconnect plan at all")
            assertEquals(ForgetOutcome.Forgotten, client.told())
            assertEquals(BrokerSession.Fresh, held(id), "and close left none")
        }

    @Test
    fun a311ClientThatIsCutLeavesItsSessionAndSaysSo() =
        against("cut") { id ->
            val client = v311(id)
            client.session(Shutdown.Immediate)
            assertEquals(ForgetOutcome.MayRemain(WhyRemains.Cut), client.told())
            assertEquals(BrokerSession.Kept, held(id))
        }

    /** 5.0 section 3.14.2.2.2: DISCONNECT with Session Expiry Interval 0. */
    @Test
    fun closeOfThe5DefaultLeavesNothing() =
        against("five") { id ->
            val client = v5(id)
            assertEquals(BrokerSession.Fresh, client.session(graceful))
            assertEquals(ForgetOutcome.Forgotten, client.told())
            assertEquals(BrokerSession.Fresh, held(id))
        }

    /** 3.1.1 [MQTT-3.1.3-7]: section 3.1.3.1 refuses a nameless client that asks for a kept session. */
    @Test
    fun anEmptyClientIdIsAccepted() =
        against("nameless") {
            assertEquals(BrokerSession.Fresh, v311("").session(graceful))
        }

    /** 3.1.1 section 3.1.2.5: neither the wipe nor the clean connection at close makes the broker publish the Will. */
    @Test
    fun theWipeAndTheCloseDoNotPublishTheWill() =
        against("will") { id ->
            held(id)
            val gone = TopicName.of("$id/gone")
            val will = Mqtt311Will.Message(gone, "will".toReadBuffer(), QoS.AtLeastOnce, Retain.Retained)
            v311(id) { it.withWill(will) }.session(graceful)
            v311("$id-reader").session(graceful) { reader ->
                val got =
                    reader.subscribe(TopicFilter.of("$id/#"), QoS.AtLeastOnce) {
                        // A retained Will would come before this message, which is published after the SUBACK.
                        reader.publish(TopicName.of("$id/after"), "x".toReadBuffer(), Confirmed.AtLeastOnce)
                        read { it.topic.toString() }.fold({ it }, { error("$it") })
                    }
                val first = (got as SubscribeResult.Acked).value
                assertEquals("$id/after", first)
            }
        }

    /** 5.0 [MQTT-3.1.4-3]: the client that lost its session to a second one with the same id is told why. */
    @Test
    fun aSecond5ClientWithTheSameIdIsTheReasonTheFirstOneSees() =
        against("twice") { id ->
            v5(id).session(Shutdown.Immediate) { first ->
                v5(id).session(graceful)
                val last = assertIs<SessionState.Closed>(first.state.first { it is SessionState.Closed }).last
                assertEquals(ReasonCode.SessionTakenOver, assertIs<End.PeerClosed>(last).code)
            }
        }

    /** The Will of [id], waited for by a reader that subscribed before [ending] ended the client that left it. */
    private suspend fun willAfter(
        id: String,
        ending: suspend () -> Unit,
    ): String {
        var will = ""
        v311("$id-reader").session(graceful) { reader ->
            val got =
                reader.subscribe(TopicFilter.of("$id/gone"), QoS.AtLeastOnce) {
                    ending()
                    read { it.topic.toString() }.fold({ it }, { error("$it") })
                }
            will = (got as SubscribeResult.Acked).value
        }
        return will
    }

    /**
     * 5.0 section 4.13: the reason of a broken rule reaches the broker, and our stream ends after it in order. The Will is not looked at:
     * mosquitto drops it for every reason but 0x04, where the specification asks that only for 0x00 ([MQTT-3.14.4-3]).
     */
    @Test
    fun theReasonOfAViolationReachesTheBrokerOn5() =
        against("breach5") { id ->
            BreachingProxy(broker, MALFORMED).use { proxy ->
                connectionScope {
                    val mqtt = connectMqtt5(transport("127.0.0.1" to proxy.port), Mqtt5Connect(id), NEVER).fold({ it }, { error("$it") })
                    val closed = mqtt.state.first { it is SessionState.Closed } as SessionState.Closed
                    assertIs<MalformedPacket>(closed.last)
                }
                assertContentEquals(byteArrayOf(0xE0.toByte(), 1, 0x81.toByte()), proxy.finishedWith())
            }
        }

    /** 3.1.1 [MQTT-4.8.0-1] and [MQTT-3.1.2-8]: the link is closed without a clean goodbye, so the Will is published. */
    @Test
    fun aViolationOn311PublishesTheWill() =
        against("breach311") { id ->
            BreachingProxy(broker, MALFORMED).use { proxy ->
                val will = Mqtt311Will.Message(TopicName.of("$id/gone"), "w".toReadBuffer(), QoS.AtLeastOnce, Retain.NotRetained)
                val ends =
                    willAfter(id) {
                        connectionScope {
                            val mqtt =
                                connectMqtt(transport("127.0.0.1" to proxy.port), Mqtt311Connect(id).withWill(will), NEVER)
                                    .fold({ it }, { error("$it") })
                            mqtt.state.first { it is SessionState.Closed }
                        }
                    }
                assertEquals("$id/gone", ends)
            }
        }

    /** 5.0 section 3.14.2.1: DISCONNECT 0x04 asks for the Will. No client call sends it: the packets are written here by the codec alone. */
    @Test
    fun aDisconnectWithWillMessagePublishesTheWill() =
        against("four") { id ->
            val will =
                Mqtt5Will.Message(
                    TopicName.of("$id/gone"),
                    "w".toReadBuffer(),
                    QoS.AtLeastOnce,
                    Retain.NotRetained,
                    WillProperties.Default,
                )
            val wire = Wire5(Mqtt5Connect(id).withWill(will))
            val ends =
                willAfter(id) {
                    Socket(broker.first, broker.second).use { socket ->
                        socket.getOutputStream().write(bytes { wire.writeConnect(it, SessionStart.Clean) }.toByteArray())
                        assertEquals(0x20, socket.getInputStream().read(), "CONNACK")
                        socket.getOutputStream().write(
                            bytes {
                                wire.writeDisconnect(
                                    it,
                                    ReasonCode.DisconnectWithWillMessage,
                                    com.ditchoom.mqtt.connection.SessionWord.Plan,
                                )
                            }.toByteArray(),
                        )
                        socket.shutdownOutput()
                        while (socket.getInputStream().read() >= 0) Unit
                    }
                }
            assertEquals("$id/gone", ends)
        }

    private fun ReadBuffer.toByteArray() = ByteArray(remaining()) { get(position() + it) }

    private companion object {
        /** A packet of the reserved type 0. */
        val MALFORMED = byteArrayOf(0, 0)
        val NEVER = MqttSettings.Default.withReconnect(Reconnect.Never)
    }
}
