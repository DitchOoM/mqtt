package com.ditchoom.mqtt.ksp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The document's `SensorApi`, compiled: what is written for it, and that the calls type-check against the real client. */
class DocumentExamplesTest {
    private val sensorApi =
        """
        package sample

        import com.ditchoom.mqtt.QoS
        import com.ditchoom.mqtt.client.*

        @MqttApi
        interface SensorApi {
            @Publish("sensors/{id}/temp", qos = QoS.AtLeastOnce)
            suspend fun report(@TopicLevel id: SensorId, reading: Reading): PublishResult

            @Publish("sensors/{id}/battery", qos = QoS.AtMostOnce)
            suspend fun battery(@TopicLevel id: SensorId, level: Battery): Qos0PublishResult

            @Subscribe("sensors/{id}/temp", qos = QoS.AtLeastOnce)
            suspend fun <R> readings(@TopicLevel id: SensorId, block: suspend Incoming<Reading>.() -> R): SubscribeResult<R>

            @Subscribe("sensors/+/temp", qos = QoS.AtLeastOnce)
            suspend fun <R> allReadings(block: suspend Incoming<Reading>.() -> R): SubscribeResult<R>

            @Subscribe("sensors/{id}/alert", qos = QoS.AtLeastOnce)
            suspend fun <R> alerts(block: suspend IncomingFrom<SensorId, Alert>.() -> R): SubscribeResult<R>

            @Subscribe("buildings/{building}/sensors/{sensor}/temp", qos = QoS.AtLeastOnce)
            suspend fun <R> readingsAt(block: suspend IncomingFrom<Place, Reading>.() -> R): SubscribeResult<R>
        }

        fun use(mqtt: Mqtt): SensorApi = SensorApi(mqtt)
        """

    @Test
    fun theSensorApiCompilesAndThePrototypeFileIsWritten() {
        val built = compile("SensorApi.kt" to sensorApi)
        println(built.generated)
        assertEquals(OK, built.result.exitCode, built.result.messages)
        assertTrue(built.generated.contains("fun SensorApi(mqtt: Mqtt): SensorApi"), built.generated)
    }
}
