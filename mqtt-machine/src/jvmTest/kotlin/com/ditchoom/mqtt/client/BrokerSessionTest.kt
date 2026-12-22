package com.ditchoom.mqtt.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Will
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.SessionState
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The session rules of docs/core-concepts/sessions against a real broker: opt-in, as [BrokerEndToEndTest]. */
class BrokerSessionTest {
    private val broker: Pair<String, Int>? =
        System.getProperty("mqtt.broker")?.let {
            val at = it.lastIndexOf(':')
            it.substring(0, at).removePrefix("[").removeSuffix("]") to it.substring(at + 1).toInt()
        }

    private fun against(
        name: String,
        block: suspend (id: String) -> Unit,
    ) {
        if (broker == null) return println("SKIPPED BrokerSessionTest $name: no -PmqttBroker=host:port")
        runBlocking(Dispatchers.Default) { block("$name-${System.nanoTime()}") }
    }

    private fun transport() = TcpConnection.transport(Dial(broker!!.first, broker.second), TransportConfig.Default)

    /** One client on an owner of its own; what the observer was told of its session. */
    private inner class Client(
        private val open: suspend ConnectionScope.(MqttSettings) -> Outcome<Mqtt>,
    ) {
        private val told = CompletableDeferred<ForgetOutcome>()
        private val settings =
            MqttSettings.Default
                .withReconnect(Reconnect.Never)
                .withObserver(Observer { if (it is MqttSessionForgotten) told.complete(it.outcome) })

        suspend fun session(
            how: Shutdown,
            use: suspend (Mqtt) -> Unit = {},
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
                val sub = reader.subscribe(TopicFilter.of("$id/#"), QoS.AtLeastOnce).fold({ it }, { error("$it") })
                // A retained Will would come before this message, which is published after the SUBACK.
                reader.publish(TopicName.of("$id/after"), "x".toReadBuffer(), QoS.AtLeastOnce)
                var first = ""
                sub.readEach {
                    first = it.topic.toString()
                    sub.unsubscribe()
                }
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
}
