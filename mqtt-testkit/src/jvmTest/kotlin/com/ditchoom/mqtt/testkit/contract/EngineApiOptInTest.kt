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
        "class E(e: MqttStoreEngine) : MqttStoreEngine by e {\n" +
            "  override fun note(session: SessionKey, entry: EntryNumber, note: EntryNote, done: Place): Noted = Noted.Taken\n" +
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

    /** What an engine says of itself: an application reads these and makes none, and its limits it says without the opt-in. */
    @Test
    fun whatOnlyAnEngineSaysNeedsTheOptIn() {
        val head = "package probe\nimport com.ditchoom.mqtt.store.*\nimport com.ditchoom.mqtt.connection.MqttEngineApi\n"
        val says =
            listOf(
                "StoreFailure.NewerFormat(2, 1)",
                "StoreFailure.Damaged(\"\")",
                "StoreFailure.StorageFailed(Throwable())",
                "StoreLimit.Entries(1, 1)",
                "StoreLimit.Bytes(1, 1, 1)",
                "StoreLimit.Device(1)",
                "StoreFill.Of(1, 1, StoreBounds.Default)",
            )
        val all = says.withIndex().joinToString("") { (i, it) -> "@OptIn(MqttEngineApi::class) val x$i = $it\n" }
        val r =
            CompileProbe.compile(
                head + all + "val bounds = StoreBounds(1, 1)\nfun f(why: StoreFailure) = why is StoreFailure.Damaged\n",
            )
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
        for (one in says) {
            val refused = CompileProbe.compile("${head}val x = $one\n")
            assertIs<CompileProbe.Result.Refused>(refused, one)
            assertTrue("MqttEngineApi" in refused.messages, "$one: ${refused.messages}")
        }
    }

    @Test
    fun theClientFactoryNeedsTheOptInToo() {
        val r = CompileProbe.compile("package probe\nimport com.ditchoom.mqtt.testkit.contract.*\nfun f(): ClientEngineFactory? = null\n")
        assertIs<CompileProbe.Result.Refused>(r)
    }
}
