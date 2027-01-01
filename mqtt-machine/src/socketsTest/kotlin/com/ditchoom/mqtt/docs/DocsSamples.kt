@file:OptIn(EngineApi::class)
@file:Suppress("unused")

package com.ditchoom.mqtt.docs

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.text.writeText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.Mqtt
import com.ditchoom.mqtt.client.MqttConnection
import com.ditchoom.mqtt.client.MqttSettings
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.SessionEnd
import com.ditchoom.mqtt.client.connectMqtt
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.client.readEach
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.SessionState
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.seconds

// The code of the pages in docs/docs: see ReadmeSamples.kt.

suspend fun gettingStarted() {
    // region gettingStarted
    connectionScope {
        val mqtt =
            connectMqtt("mqtt://test.mosquitto.org", Mqtt311Connect("my-client"))
                .fold({ it }, { error("not opened: $it") })
        mqtt.subscribe(TopicFilter.of("test/+"), QoS.AtLeastOnce) {
            val sent = mqtt.publish(TopicName.of("test/123"), "hello".toReadBuffer(), Confirmed.AtLeastOnce)
            check(sent is PublishResult.Acked) { "not acknowledged: $sent" }
            read { message -> message.payload.readText(message.payload.remaining(), Charset.UTF8) }
                .fold({ println("received: $it") }, { println("the subscription ended: $it") })
        }
    }
    // endregion
}

suspend fun ConnectionScope.version5() {
    // region version5
    val mqtt =
        connectMqtt5("mqtt://broker.example.com", Mqtt5Connect("sensor-7"))
            .fold({ it }, { error("not opened: $it") })
    // endregion
}

suspend fun ConnectionScope.withSettings() {
    // region settings
    val settings =
        MqttSettings.Default
            .withConnAckWithin(5.seconds)
            .withCloseWithin(2.seconds)
    val mqtt =
        connectMqtt("mqtt://broker.example.com", Mqtt311Connect("sensor-7"), settings)
            .fold({ it }, { error("not opened: $it") })
    // endregion
}

suspend fun watches(mqtt: Mqtt<*>) {
    // region watch
    val live = mqtt.connection.first { it is MqttConnection.Connected }
    println("connected, the broker says the session is: ${(live as MqttConnection.Connected).session}")
    mqtt.close()
    mqtt.state.first { it is SessionState.Closed }
    // endregion
}

suspend fun leaves(mqtt: Mqtt<*>) {
    // region leave
    when (val end = mqtt.endSession(5.seconds)) {
        is SessionEnd.Ended -> println("the session is gone here and at the broker, or may remain there: $end")
        else -> println("it was over already: $end")
    }
    // endregion
}

suspend fun publishesAValue(mqtt: Mqtt<PublishResult.Settled>) {
    // region typedPublish
    val celsius =
        object : Encoder<Double> {
            override fun encode(
                buffer: WriteBuffer,
                value: Double,
                context: EncodeContext,
            ) {
                buffer.writeText(value.toString(), Charset.UTF8)
            }
        }
    val result = mqtt.publish(TopicName.of("sensors/7/temp"), 21.5, celsius, Confirmed.AtLeastOnce)
    // endregion
}

suspend fun readsValues(mqtt: Mqtt<PublishResult.Settled>) {
    // region typedRead
    mqtt.subscribe(TopicFilter.of("sensors/+/temp"), QoS.AtLeastOnce) {
        readEach(
            decode = { payload -> payload.readText(payload.remaining(), Charset.UTF8).toDouble() },
            unreadable = { println("not a number: ${it.why}") },
        ) { celsius ->
            println("$celsius degrees")
        }
    }
    // endregion
}
