package com.ditchoom.mqtt.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.client.MqttProtocol
import com.ditchoom.mqtt.client.MqttSettings
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.testkit.flight.ReplayEvidence
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope

/**
 * `runTest` for a test of an MQTT client, which can be replayed when it fails. [body] gets the settings to give its client, one that
 * connects as [connect]: they keep what it went through. When the body throws, the recording is written beside the test's other evidence
 * and the failure names the file and the line that plays it:
 *
 * ```
 * replay recording: build/core-flight/LampTest/turnsOn.replay.recording
 * play it with: replayTest(recordingFile("build/core-flight/LampTest/turnsOn.replay.recording"), MqttProtocol(/* as the test made it */))
 * ```
 *
 * A passing test writes nothing. The file holds the test's topics and payloads, so on a CI machine it is written only when [onCi] is
 * [RealBytesOnCi.Allow]: say so when the test's data is made up.
 */
@RecordsRealBytes
public fun mqttRecordedTest(
    connect: Mqtt5Connect,
    settings: MqttSettings = MqttSettings.Default,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
    body: suspend TestScope.(MqttSettings) -> Unit,
): TestResult = recorded(MqttProtocol(connect, settings), settings, onCi, body)

/** As the other, for a 3.1.1 client. */
@RecordsRealBytes
public fun mqttRecordedTest(
    connect: Mqtt311Connect,
    settings: MqttSettings = MqttSettings.Default,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
    body: suspend TestScope.(MqttSettings) -> Unit,
): TestResult = recorded(MqttProtocol(connect, settings), settings, onCi, body)

@RecordsRealBytes
private fun recorded(
    protocol: MqttProtocol,
    settings: MqttSettings,
    onCi: RealBytesOnCi,
    body: suspend TestScope.(MqttSettings) -> Unit,
): TestResult {
    val recorder = Recorder(16.MiB, WhenFull.Stop)
    return recordedTest(ReplayEvidence(recorder, protocol, BufferFactory.managed(), onCi)) { body(settings.withReplay(recorder)) }
}
