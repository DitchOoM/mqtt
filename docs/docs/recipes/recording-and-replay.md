---
title: Recording & Replay
---

# Recording & Replay

A client can keep everything it went through: the packets that arrived, the calls your app made, when each thing happened and how each
connection ended. A test plays that recording again in milliseconds, with no broker and no network. Use it to turn a bug report into a
test, or to test your app against a real session you recorded once.

You need `com.ditchoom:mqtt-testkit` in your test dependencies.

## A failing test that you can replay

`mqttRecordedTest` is `runTest` with a recording. Give your client the settings it hands you:

```kotlin
private val connect = Mqtt5Connect("lamp-1")

@OptIn(RecordsRealBytes::class)
@Test
fun turnsOn() = mqttRecordedTest(connect) { settings ->
    val mqtt = owner.connectMqtt5(transport, connect, settings).fold({ it }, { error("$it") })
    // ... the test ...
}
```

When the test fails, its message says where the recording is and how to play it:

```text
replay recording: build/core-flight/LampTest/turnsOn.replay.recording
play it with: replayTest(recordingFile("build/core-flight/LampTest/turnsOn.replay.recording"), MqttProtocol(/* as the test made it */))
```

A passing test writes nothing. On a CI machine the file is written only when you say so with `onCi = RealBytesOnCi.Allow`, because it holds
the test's topics and payloads. Allow it when that data is made up, and keep the file as a build artifact.

## Playing a session

`replayTest` runs the client's own session over the recording. Give `MqttProtocol` the CONNECT and the settings the client had:

```kotlin
@Test
fun theLostAcknowledgement() =
    replayTest(recordingFile("src/commonTest/recordings/lost-ack.rec"), MqttProtocol(connect)) { played ->
        played.assertSameAsRecorded()
    }
```

It fails with the first difference: at which input, what the recorded client wrote, and what this one wrote. Your message handlers do not
run again. The recording says when each message was given back.

## Testing your app against a recorded session

Write the app's part once, as a function of `AppRun`:

```kotlin
suspend fun AppRun.lamp(): String {
    val owner = ConnectionScope(backgroundScope, config)
    val mqtt = owner.connectMqtt5(transport(Dial("broker.example", 1883)), connect, mqttSettings).fold({ it }, { error("$it") })
    val said = mqtt.publish(TopicName.of("lamp/1/state"), "on".toReadBuffer(), Confirmed.AtLeastOnce)
    return if (said is PublishResult.Acked) "acknowledged" else "$said"
}

// Once, on your machine, with the real broker:
suspend fun record() = println(recordApp("src/commonTest/recordings/lamp.rec", MqttPeer.of(connect)) { lamp() })

// In every test run, with no broker:
@Test
fun theStateIsAcknowledged() =
    appReplayTest(recordingFile("src/commonTest/recordings/lamp.rec"), MqttPeer.of(connect)) {
        assertEquals("acknowledged", lamp())
    }
```

`MqttPeer` plays the broker's side as a tape. The app has to make the same calls in the same order, because the broker's packets name the
packet identifiers of the recorded session. If the app sends less than it did, or connects more often, the test says so.

A 5.0 `request` picks new Correlation Data on every run, so the recorded response does not fit it. Replay requests with `replayTest`.

## What is in a recording

- **Topics and payloads, whole.** Treat a file like the data in it. `recordApp(..., secrets = Secrets.of("token-771"))` replaces the
  secrets you name, in topics and payloads, by `x` of the same length.
- **Never the user name, the password or 5.0 authentication data.** `x` stands in their place, also in the checksums. **Their
  length stays visible, so do not record with a password whose length alone helps to guess it.** Any credentials of the same length play the
  file. Over WebSocket the recording has the MQTT packets, and nothing of the WebSocket's handshake or frames.
- **Not the second connection of a 3.1.1 close**, which only tells the broker to forget the session.

To record without the test kit, give the client a recorder: `MqttSettings.Default.withReplay(Recorder(16.MiB, WhenFull.Stop))`. Without it
the client keeps nothing.
