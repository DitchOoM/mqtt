@file:OptIn(RecordsRealBytes::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.mqtt.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.client.MqttProtocol
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.testkit.flight.recordingFile
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A test of an MQTT client that fails leaves its recording, and says how to play it. */
class MqttRecordedTestTest {
    private val connect = Mqtt5Connect("probe")

    private suspend fun TestScope.clientOn(settings: com.ditchoom.mqtt.client.MqttSettings) {
        val transport = VirtualTransport(VirtualClock(), BufferFactory.managed())
        val pump = StandardTestDispatcher(testScheduler)
        ConnectionScope(backgroundScope, TransportConfig.Default.withEndWork(pump))
            .connectMqtt5(transport, connect, settings, pump = pump)
            .fold({ }, { error("$it") })
        testScheduler.runCurrent()
        assertTrue(transport.open().writtenHex().startsWith("10"), "CONNECT is written")
    }

    @Test
    fun aFailingTestNamesItsRecordingAndTheLineThatPlaysIt() {
        val failure =
            assertFailsWith<Throwable> {
                mqttRecordedTest(connect, onCi = RealBytesOnCi.Allow) { settings ->
                    clientOn(settings)
                    throw AssertionError("the lamp did not turn on")
                }
            }
        val said = "$failure"
        assertTrue("the lamp did not turn on" in said, said)
        val path = Regex("replay recording: (\\S+)").find(said)?.groupValues?.get(1) ?: throw AssertionError(said)
        assertTrue("play it with: replayTest(recordingFile(\"$path\"), MqttProtocol(" in said, said)
        // The path is from the repository's folder, as a person copies it; a test runs in its module's.
        val file = listOf(File(path), File("..", path)).first { it.exists() }
        replayTest(recordingFile(file.path), MqttProtocol(connect)) { it.assertSameAsRecorded() }
        file.delete()
    }

    @Test
    fun aPassingTestWritesNothing() {
        val before = recordings()
        mqttRecordedTest(connect, onCi = RealBytesOnCi.Allow) { clientOn(it) }
        assertEquals(before, recordings())
    }

    private fun recordings() =
        File("build")
            .walk()
            .filter { it.name.endsWith(".replay.recording") }
            .map { it.path }
            .toSet()
}
