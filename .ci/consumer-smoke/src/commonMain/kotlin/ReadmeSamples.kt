@file:Suppress("unused")

package smoke

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.Cancellation
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.Mqtt
import com.ditchoom.mqtt.client.MqttStore
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.Qos0PublishResult
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.connectMqtt
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Credentials
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.connectionScope

// The code of the Readme (the blocks up to "Over WebSocket"), compiled by a project that knows the library only as a published
// dependency. Nothing here runs; it has to compile against the published API on every target. (A copy of the compiled regions of
// mqtt-machine's ReadmeSamples.kt.)

suspend fun connectPlain() {
    // region connect
    connectionScope {
        val mqtt =
            connectMqtt("mqtt://broker.example.com", Mqtt311Connect("sensor-7"))
                .fold({ it }, { error("not opened: $it") })
        // It dials in the background, and dials again when the link is lost.
    }
    // endregion
}

suspend fun ConnectionScope.connectTls() {
    // region connectTls
    val login =
        Mqtt311Connect("sensor-7")
            .withCredentials(Mqtt311Credentials.UsernameAndPassword("sensor", "secret".toReadBuffer()))
    val mqtt =
        connectMqtt("mqtts://broker.example.com", login)
            .fold({ it }, { error("not opened: $it") })
    // endregion
}

suspend fun publishes(mqtt: Mqtt<PublishResult.Settled>) {
    // region publish
    val topic = TopicName.of("sensors/7/temp")
    when (val result = mqtt.publish(topic, "21.5".toReadBuffer(), Confirmed.AtLeastOnce)) {
        is PublishResult.Acked -> println("the broker has it")
        is PublishResult.SentNoAck -> println("sent, no answer: it may have arrived (${result.why})")
        is PublishResult.Failed -> println("it never left: ${result.why}")
    }
    // endregion
}

suspend fun publishesAtMostOnce(mqtt: Mqtt<PublishResult.Settled>) {
    // region publishQos0
    val topic = TopicName.of("sensors/7/temp")
    when (val result = mqtt.publishAtMostOnce(topic, "21.5".toReadBuffer())) {
        Qos0PublishResult.Sent -> println("written to the link")
        is Qos0PublishResult.Failed -> println("not written: ${result.why}")
    }
    // endregion
}

suspend fun cancelsAPublish(mqtt: Mqtt<PublishResult.Settled>) {
    // region cancel
    val topic = TopicName.of("sensors/7/temp")
    val handle = mqtt.publishTracked(topic, "21.5".toReadBuffer(), Confirmed.ExactlyOnce)
    when (handle.cancel()) {
        Cancellation.Cancelled -> println("nothing of it was written, and nothing will be")
        Cancellation.TooLate -> println("it is on its way; await() says how it ended")
    }
    // endregion
}

suspend fun subscribes(mqtt: Mqtt<PublishResult.Settled>) {
    // region subscribe
    val result =
        mqtt.subscribe(TopicFilter.of("sensors/+/temp"), QoS.AtLeastOnce) {
            readEach { message ->
                println(message.payload.readText(message.payload.remaining(), Charset.UTF8))
            }
        }
    if (result !is SubscribeResult.Acked) println("not subscribed: $result")
    // endregion
}

suspend fun ConnectionScope.keepsTheSession() {
    // region store
    val store = MqttStore.inMemory(BrokerEndpoint("broker.example.com"))
    val connect = Mqtt311Connect("sensor-7").withSessionPolicy(SessionPolicy.AlwaysResume)
    val mqtt =
        connectMqtt("mqtt://broker.example.com", connect, store)
            .fold({ it }, { error("not opened: $it") })
    when (val result = mqtt.publish(TopicName.of("sensors/7/temp"), "21.5".toReadBuffer(), Confirmed.AtLeastOnce)) {
        is PublishResult.Acked -> println("the broker has it")
        is PublishResult.SentNoAck -> println("sent, no answer: it may have arrived")
        is PublishResult.Failed -> println("it never left: ${result.why}")
        is PublishResult.QueuedInStore -> println("not sent now, a later run sends it: ${result.why}")
    }
    // endregion
}
