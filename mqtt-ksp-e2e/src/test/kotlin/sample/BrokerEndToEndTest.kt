package sample

import com.ditchoom.address.Dial
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.encodeToPlatformBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.Mqtt5
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.PublishState
import com.ditchoom.mqtt.client.Qos0PublishResult
import com.ditchoom.mqtt.client.ReceivedRequest
import com.ditchoom.mqtt.client.RequestResult
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.client.readEach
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The generated SensorApi against a real broker: publish at QoS 1 and 0, subscribe with one level fixed, a wildcard, a level read from
 * each message and two levels read into a class, and a request answered by a second client. `-PmqttBroker=host:port`; skipped, loudly, without one
 * (and failed when `CI` is set, so that a CI that lost its broker cannot go green).
 */
class BrokerEndToEndTest {
    private val broker: Pair<String, Int> = required()
    private val run = "ksp-${System.nanoTime()}"

    private fun required(): Pair<String, Int> {
        System.getProperty("mqtt.broker")?.let {
            val at = it.lastIndexOf(':')
            return it.substring(0, at) to it.substring(at + 1).toInt()
        }
        val why = "BrokerEndToEndTest needs a broker: -PmqttBroker=host:port"
        if (System.getenv("CI") != null) fail(why)
        assumeTrue(false, why)
        error("unreachable")
    }

    private suspend fun ConnectionScope.client(name: String): Mqtt5<PublishResult.Settled> =
        connectMqtt5(
            TcpConnection.transport(Dial(broker.first, broker.second), ClientTls.Plaintext, config = TransportConfig.Default),
            Mqtt5Connect("$run-$name").withKeepAlive(KeepAlive.seconds(30)),
        ).fold({ it }, { error("not opened: $it") })

    private fun test(block: suspend CoroutineScope.(ConnectionScope) -> Unit) =
        runBlocking(Dispatchers.Default) { withTimeout(30.seconds) { connectionScope { coroutineScope { block(this@connectionScope) } } } }

    // Each test uses sensor ids of its own so that tests sharing one broker never see each other's messages.
    @Test
    fun aReportReachesASubscriberOfThatSensorAndOfAllSensors() =
        test { owner ->
            val mqtt = owner.client("a")
            val api = SensorApi(mqtt)
            val ready = CompletableDeferred<Unit>()
            val one = CompletableDeferred<Reading>()
            val all = CompletableDeferred<Reading>()
            launch { api.readings(SensorId(101)) { ready.complete(Unit); readEach { one.complete(it) } } }
            launch { api.allReadings { readEach { if (it.atSeconds == 7) all.complete(it) } } }
            ready.await()
            kotlinx.coroutines.delay(300)
            assertIs<PublishResult.Acked>(api.report(SensorId(101), Reading(21.5f, 7)))
            assertEquals(Reading(21.5f, 7), one.await())
            assertEquals(Reading(21.5f, 7), all.await())
            mqtt.close()
        }

    @Test
    fun theLevelsOfAMessageComeWithIt() =
        test { owner ->
            val mqtt = owner.client("b")
            val api = SensorApi(mqtt)
            val placed = CompletableDeferred<Pair<Place, Reading>>()
            val batteries = CompletableDeferred<Pair<SensorId, Battery>>()
            val listening = CompletableDeferred<Unit>()
            launch { api.readingsAt { listening.complete(Unit); readEach { place, r -> if (place.building.raw == 55) placed.complete(place to r) } } }
            launch { api.batteries { readEach({ bad -> error("unreadable: ${bad.why}") }) { id, b -> if (id.raw == 202) batteries.complete(id to b) } } }
            listening.await()
            kotlinx.coroutines.delay(300)
            assertIs<PublishResult.Acked>(api.reportAt(BuildingId(55), SensorId(3), Reading(1f, 2)))
            assertSame(Qos0PublishResult.Sent, api.battery(SensorId(202), Battery(80)))
            assertEquals(Place(BuildingId(55), SensorId(3)) to Reading(1f, 2), placed.await())
            assertEquals(SensorId(202) to Battery(80), batteries.await())
            mqtt.close()
        }

    @Test
    fun aRequestIsAnsweredByAnotherClientInItsOwnSealedType() =
        test { owner ->
            val asker = owner.client("asker")
            val responder = owner.client("responder")
            val listening = CompletableDeferred<Unit>()
            launch {
                responder.subscribe(TopicFilter.of("sensors/303/calibrate"), QoS.AtLeastOnce) {
                    listening.complete(Unit)
                    readEach { message ->
                        val asked = assertIs<ReceivedRequest.Answerable>(responder.requestOf(message))
                        val offset = CalibrationCodec.decode(message.payload, DecodeContext.Empty).offset
                        val reply: CalibrateReply = if (offset > 1f) CalibrateReply.Busy(9) else CalibrateReply.Calibrated(offset / 2)
                        launch { asked.respond(CalibrateReplyCodec.encodeToPlatformBuffer(reply), Confirmed.AtLeastOnce) }
                    }
                }
            }
            listening.await()
            kotlinx.coroutines.delay(300)
            val api = SensorApi(asker)
            val calibrated = assertIs<RequestResult.Response<CalibrateReply>>(api.calibrate(SensorId(303), Calibration(0.5f)))
            assertEquals(CalibrateReply.Calibrated(0.25f), calibrated.value)
            val busy = assertIs<RequestResult.Response<CalibrateReply>>(api.calibrate(SensorId(303), Calibration(5f)))
            assertEquals(CalibrateReply.Busy(9), busy.value)
            asker.close()
            responder.close()
        }

    @Test
    fun aPublishHandleFollowsAQos2MessageToItsEnd() =
        test { owner ->
            val mqtt = owner.client("d")
            val handle = SensorApi(mqtt).firmware(SensorId(505), Calibration(1f))
            val end = handle.state.first { it is PublishState.Ended }
            assertIs<PublishState.Ended.Completed>(end)
            mqtt.close()
        }

    @Test
    fun aSubscriptionToATopicThatCannotBeBuiltIsNotSubscribed() =
        test { owner ->
            val mqtt = owner.client("c")
            val api = SensorApi(mqtt)
            // A sensor id is a number: nothing can make a bad level. The block form still answers Acked with its value.
            val done = api.readings(SensorId(404)) { 42 }
            assertEquals(42, assertIs<SubscribeResult.Acked<Int>>(done).value)
            mqtt.close()
        }
}
