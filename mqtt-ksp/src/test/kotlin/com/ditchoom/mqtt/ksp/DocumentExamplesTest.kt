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

    private fun apiIn(
        pkg: String,
        text: String,
    ) = """
        package $pkg
        import com.ditchoom.mqtt.QoS
        import com.ditchoom.mqtt.client.*
        import sample.*
        $text
        """

    @Test
    fun thePublishEncodesIntoTheClientsOwnMemoryAndNoHelpersAreCopied() {
        val built = compile("SensorApi.kt" to sensorApi)
        assertTrue(built.generated.contains("mqtt.publish(topic, reading, ReadingCodec, Confirmed.AtLeastOnce)"), built.generated)
        assertTrue(built.generated.contains("mqtt.publishAtMostOnce(topic, level, BatteryCodec)"), built.generated)
        assertTrue(!built.generated.contains("encodeToPlatformBuffer"), built.generated)
        assertTrue(!built.generated.contains("private fun apiIs"), built.generated)
        assertTrue(built.generated.contains("OptIn(MqttGeneratedApi::class)"), built.generated)
    }

    @Test
    fun anInternalInterfaceGetsAnInternalFunction() {
        val built =
            compile(
                "In.kt" to
                    apiIn(
                        "sample",
                        """@MqttApi internal interface Hidden { @Publish("a", QoS.AtMostOnce) suspend fun f(r: Reading): Qos0PublishResult }
                    internal fun hidden(m: Mqtt): Hidden = Hidden(m)""",
                    ),
            )
        assertEquals(OK, built.result.exitCode, built.result.messages)
        assertTrue(built.generated.contains("internal fun Hidden(mqtt: Mqtt): Hidden"), built.generated)
    }

    @Test
    fun aNestedInterfaceAndTwoOfOneNameInOtherPackagesWork() {
        val built =
            compile(
                "Nested.kt" to
                    apiIn(
                        "one",
                        """class Outer { @MqttApi interface Api { @Publish("a", QoS.AtMostOnce) suspend fun f(r: Reading): Qos0PublishResult } }
                    @MqttApi interface Api { @Publish("b", QoS.AtMostOnce) suspend fun f(r: Reading): Qos0PublishResult }
                    fun nested(m: Mqtt): Outer.Api = OuterApi(m)
                    fun top(m: Mqtt): Api = Api(m)""",
                    ),
                "Other.kt" to
                    apiIn(
                        "two",
                        """@MqttApi interface Api { @Publish("c", QoS.AtMostOnce) suspend fun f(r: Reading): Qos0PublishResult }
                    fun other(m: Mqtt): Api = Api(m)""",
                    ),
            )
        assertEquals(OK, built.result.exitCode, built.result.messages)
    }

    @Test
    fun aRequestTakesTheFiveOhClientAndEncodesAndDecodesWithBothCodecs() {
        val built =
            compile(
                "Req.kt" to
                    apiIn(
                        "sample",
                        """@com.ditchoom.buffer.codec.annotations.UseCodec(CalibrateReplyCodec::class) @MqttApi interface Calibrator {
                            @Request("sensors/{id}/calibrate", qos = QoS.AtLeastOnce)
                            suspend fun calibrate(@TopicLevel id: SensorId, by: Calibration): RequestResult<CalibrateReply>
                            @Request("sensors/{id}/calibrate", qos = QoS.AtLeastOnce)
                            fun calibrating(@TopicLevel id: SensorId, by: Calibration): RequestHandle<CalibrateReply>
                            @Request("sensors/{id}/calibrate", qos = QoS.AtMostOnce)
                            suspend fun quick(@TopicLevel id: SensorId, by: Calibration): Qos0RequestResult<CalibrateReply>
                        }
                        fun five(m: Mqtt5): Calibrator = Calibrator(m)""",
                    ),
            )
        println(built.generated)
        assertEquals(OK, built.result.exitCode, built.result.messages)
        assertTrue(built.generated.contains("mqtt.request(topic, `by`, CalibrationCodec, Confirmed.AtLeastOnce"), built.generated)
        assertTrue(built.generated.contains("mqtt.requestTracked(topic, `by`, CalibrationCodec"), built.generated)
        assertTrue(built.generated.contains("mqtt.requestAtMostOnce(topic, `by`, CalibrationCodec"), built.generated)
        assertTrue(built.generated.contains("fun Calibrator(mqtt: Mqtt5): Calibrator"), built.generated)
    }

    @Test
    fun aRequestOnAnMqtt311ClientDoesNotCompile() {
        val built =
            compile(
                "Req.kt" to
                    apiIn(
                        "sample",
                        """@com.ditchoom.buffer.codec.annotations.UseCodec(CalibrateReplyCodec::class) @MqttApi interface Calibrator {
                            @Request("sensors/{id}/calibrate", qos = QoS.AtLeastOnce)
                            suspend fun calibrate(@TopicLevel id: SensorId, by: Calibration): RequestResult<CalibrateReply>
                        }
                        fun three(m: Mqtt): Calibrator = Calibrator(m)""",
                    ),
            )
        assertEquals(com.tschuchort.compiletesting.KotlinCompilation.ExitCode.COMPILATION_ERROR, built.result.exitCode)
        assertTrue(built.result.messages.contains("Mqtt5"), built.result.messages)
    }

    @Test
    fun aQos0RequestHasNoHandle() {
        val built =
            compile(
                "Req.kt" to
                    apiIn(
                        "sample",
                        """@com.ditchoom.buffer.codec.annotations.UseCodec(CalibrateReplyCodec::class) @MqttApi interface Calibrator {
                            @Request("a", qos = QoS.AtMostOnce)
                            fun quick(by: Calibration): RequestHandle<CalibrateReply>
                        }""",
                    ),
            )
        assertEquals(com.tschuchort.compiletesting.KotlinCompilation.ExitCode.COMPILATION_ERROR, built.result.exitCode)
        assertTrue(built.result.messages.contains("a QoS 0 request has no handle"), built.result.messages)
    }

    @Test
    fun aPublishCanReturnAHandleToWatchIt() {
        val built =
            compile(
                "Pub.kt" to
                    apiIn(
                        "sample",
                        """@MqttApi interface Firmware {
                            @Publish("sensors/{id}/firmware", qos = QoS.ExactlyOnce)
                            suspend fun firmware(@TopicLevel id: SensorId, image: Calibration): PublishHandle
                        }""",
                    ),
            )
        assertEquals(OK, built.result.exitCode, built.result.messages)
        assertTrue(built.generated.contains("mqtt.publishTracked(topic, image, CalibrationCodec, Confirmed.ExactlyOnce)"), built.generated)
        assertTrue(built.generated.contains("PublishHandle.notSent(InvalidTopicLevel"), built.generated)
    }

    @Test
    fun aQos0PublishHasNoHandle() {
        val built =
            compile(
                "Pub.kt" to
                    apiIn(
                        "sample",
                        """@MqttApi interface Firmware {
                            @Publish("a", qos = QoS.AtMostOnce)
                            suspend fun firmware(image: Calibration): PublishHandle
                        }""",
                    ),
            )
        assertEquals(com.tschuchort.compiletesting.KotlinCompilation.ExitCode.COMPILATION_ERROR, built.result.exitCode)
        assertTrue(built.result.messages.contains("a QoS 0 publish has no handle"), built.result.messages)
    }
}
