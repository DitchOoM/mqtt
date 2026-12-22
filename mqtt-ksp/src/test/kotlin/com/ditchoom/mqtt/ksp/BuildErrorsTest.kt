package com.ditchoom.mqtt.ksp

import com.tschuchort.compiletesting.KotlinCompilation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What cannot work is a build error at the source line, in words that say what to write instead. */
class BuildErrorsTest {
    private fun api(body: String) =
        """
        package sample
        import com.ditchoom.mqtt.QoS
        import com.ditchoom.mqtt.client.*
        class Bare(val x: Int)
        @MqttApi
        interface Api {
        $body
        }
        """

    private fun refused(
        body: String,
        message: String,
    ) {
        val built = compile("Api.kt" to api(body))
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, built.result.exitCode, built.result.messages)
        assertTrue(built.result.messages.contains(message), "expected \"$message\" in:\n${built.result.messages}")
        assertTrue(built.result.messages.contains("Api.kt:"), "the error names its source line:\n${built.result.messages}")
    }

    @Test
    fun aWildcardInAPublishIsRefused() =
        refused(
            """@Publish("sensors/+/temp", QoS.AtLeastOnce) suspend fun f(r: Reading): PublishResult""",
            "has a wildcard",
        )

    @Test
    fun aLevelWithoutItsParameterIsRefused() =
        refused(
            """@Publish("sensors/{id}/temp", QoS.AtLeastOnce) suspend fun f(r: Reading): PublishResult""",
            "{id} in the topic of f has no @TopicLevel parameter",
        )

    @Test
    fun aTopicLevelThatTheTopicDoesNotNameIsRefused() =
        refused(
            """@Publish("sensors/temp", QoS.AtLeastOnce) suspend fun f(@TopicLevel id: SensorId, r: Reading): PublishResult""",
            "@TopicLevel id matches no {id}",
        )

    @Test
    fun theLevelsOfAnIncomingFromMustBeNamedLikeTheTopic() =
        refused(
            """@Subscribe("a/{building}/b/{sensor}", QoS.AtLeastOnce)
               suspend fun <R> f(block: suspend IncomingFrom<Place, Reading>.() -> R): SubscribeResult<R>
               @Subscribe("a/{room}/b/{sensor}", QoS.AtLeastOnce)
               suspend fun <R> g(block: suspend IncomingFrom<Place, Reading>.() -> R): SubscribeResult<R>""",
            "the names must be the same",
        )

    @Test
    fun aLevelNobodyPassesNorReadsIsRefused() =
        refused(
            """@Subscribe("sensors/{id}/temp", QoS.AtLeastOnce) suspend fun <R> f(block: suspend Incoming<Reading>.() -> R): SubscribeResult<R>""",
            "is read from each message: take IncomingFrom",
        )

    @Test
    fun anIncomingFromWithNoLevelToReadIsRefused() =
        refused(
            """@Subscribe("sensors/+/temp", QoS.AtLeastOnce) suspend fun <R> f(block: suspend IncomingFrom<SensorId, Reading>.() -> R): SubscribeResult<R>""",
            "has no {level} for it to read",
        )

    @Test
    fun aLevelTypeThatIsNotAPartIsRefused() =
        refused(
            """@Publish("a/{x}", QoS.AtLeastOnce) suspend fun f(@TopicLevel x: Bare, r: Reading): PublishResult""",
            "Bare",
        )

    @Test
    fun aMessageWithoutACodecIsRefusedAtItsParameter() =
        refused(
            """@Publish("a/b", QoS.AtLeastOnce) suspend fun f(r: Bare): PublishResult""",
            "Bare has no codec",
        )

    @Test
    fun theResultMustMatchTheQos() =
        refused(
            """@Publish("a/b", QoS.AtMostOnce) suspend fun f(r: Reading): PublishResult""",
            "f is QoS.AtMostOnce: it returns Qos0PublishResult",
        )

    @Test
    fun aRequestAsksForBothCodecs() {
        val built =
            compile(
                "Api.kt" to
                    api(
                        """@Request("a/b", QoS.AtLeastOnce) suspend fun f(q: Bare): RequestResult<Other>""",
                    ) + "\nclass Other(val y: Int)\n",
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, built.result.exitCode)
        assertTrue(built.result.messages.contains("Bare has no codec"), built.result.messages)
        assertTrue(built.result.messages.contains("Other has no codec"), built.result.messages)
    }

    @Test
    fun aTextLevelWithASeparatorIsCheckedWhenSending() {
        val built =
            compile(
                "Api.kt" to
                    api("""@Publish("a/{name}", QoS.AtLeastOnce) suspend fun f(@TopicLevel name: String, r: Reading): PublishResult"""),
            )
        assertEquals(OK, built.result.exitCode, built.result.messages)
        assertTrue(built.generated.contains("return PublishResult.notSent(InvalidTopicLevel(\"name\"))"), built.generated)
    }
}
