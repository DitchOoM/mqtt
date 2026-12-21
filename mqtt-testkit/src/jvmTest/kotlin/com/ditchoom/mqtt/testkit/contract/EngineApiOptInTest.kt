package com.ditchoom.mqtt.testkit.contract

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The engine contracts need an explicit opt-in, and the compiler enforces it (an error, not a warning): writing an engine
 * without `@OptIn(MqttEngineApi::class)` does not compile; with it, it does.
 */
class EngineApiOptInTest {
    private val prelude =
        "package probe\nimport com.ditchoom.mqtt.store.*\nimport com.ditchoom.mqtt.connection.*\n" +
            "import com.ditchoom.buffer.pool.ByteSegments\nimport com.ditchoom.mqtt.SessionKey\n"
    private val engine =
        "class E : MqttStoreEngine {\n" +
            "  override fun append(session: SessionKey, record: RecordKind, bytes: ByteSegments, done: Place): Append = Append.Full\n" +
            "  override fun endOfPass() = Unit\n" +
            "  override suspend fun recover(session: SessionKey, each: RecoveredRecord.() -> Unit): Recovered = Recovered.NothingStored\n" +
            "}\n"

    @Test
    fun anEngineWithTheOptInCompiles() {
        val r = CompileProbe.compile("$prelude@OptIn(MqttEngineApi::class)\n$engine")
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun anEngineWithoutTheOptInDoesNotCompile() {
        val r = CompileProbe.compile(prelude + engine)
        assertIs<CompileProbe.Result.Refused>(r)
        assertTrue("MqttEngineApi" in r.messages, r.messages)
    }

    @Test
    fun theClientFactoryNeedsTheOptInToo() {
        val r = CompileProbe.compile("package probe\nimport com.ditchoom.mqtt.testkit.contract.*\nfun f(): ClientEngineFactory? = null\n")
        assertIs<CompileProbe.Result.Refused>(r)
    }
}
