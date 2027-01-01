# MQTT for Kotlin

[![License](https://img.shields.io/github/license/DitchOoM/mqtt.svg)](LICENSE)

An MQTT 3.1.1 and 5.0 client for Kotlin Multiplatform. It is built on [socket](https://github.com/DitchOoM/socket) and
[buffer](https://github.com/DitchOoM/buffer), and it runs on any reliable byte stream: TCP, TLS, WebSocket, one QUIC stream,
or a transport you write.

- One coroutines API on the JVM, Android, Apple platforms, Node.js and Linux.
- QoS 0, 1 and 2, with the session kept across reconnects.
- Every call answers with a result you match on. What you can act on is a result, not an exception.
- Payloads are buffers. The library does not copy them into `ByteArray`s.

This is an alpha. The API can still change between alphas, and the [changelog](CHANGELOG.md) says how.

## Install

This stack is built on socket `5.0.0-alpha21`, buffer `7.0.0-alpha15` and Kotlin `2.5.0`. It is published as an alpha, `4.0.0-alpha01`, beside the stable
3.0.0 (`mqtt-client`, the old client): no build receives an alpha unless it names the version, and `latest.release` stays on 3.0.0.
[The migration page](docs/docs/migration.md) says what changed. The coordinates are:

```kts
dependencies {
    implementation("com.ditchoom:mqtt-machine:4.0.0-alpha01")
}
```

`mqtt-machine` brings `mqtt-core`, `mqtt-v311`, `mqtt-v5` and the TCP and TLS transport. For the other carriers, add the module
that makes them, at the socket version above:

```kts
dependencies {
    implementation("com.ditchoom:websocket:5.0.0-alpha21")    // MQTT over WebSocket
    implementation("com.ditchoom:quic-quiche:5.0.0-alpha21")   // MQTT over a QUIC stream
}
```

`mqtt-machine` itself never depends on them.

## Connect

A client belongs to a `ConnectionScope`. It ends when the scope ends: it says DISCONNECT and closes the link. Connect with the
address of the broker. `mqtt://` is clear text (port 1883) and `mqtts://` is TLS (port 8883).

```kotlin region=connect
connectionScope {
    val mqtt =
        connectMqtt("mqtt://broker.example.com", Mqtt311Connect("sensor-7"))
            .fold({ it }, { error("not opened: $it") })
    // It dials in the background, and dials again when the link is lost.
}
```

`connectMqtt` answers at once. The client dials in the background and dials again when the link is lost. It answers a failure
if the address is not an address or the scope is already ending. The login is not part of an address, because addresses end up in
logs. It goes in the CONNECT:

```kotlin region=connectTls
val login =
    Mqtt311Connect("sensor-7")
        .withCredentials(Mqtt311Credentials.UsernameAndPassword("sensor", "secret".toReadBuffer()))
val mqtt =
    connectMqtt("mqtts://broker.example.com", login)
        .fold({ it }, { error("not opened: $it") })
```

For MQTT 5.0 use `connectMqtt5` and `Mqtt5Connect`.

## Publish

`publish` waits for the broker's first answer and tells you which one it got:

```kotlin region=publish
val topic = TopicName.of("sensors/7/temp")
when (val result = mqtt.publish(topic, "21.5".toReadBuffer(), Confirmed.AtLeastOnce)) {
    is PublishResult.Acked -> println("the broker has it")
    is PublishResult.SentNoAck -> println("sent, no answer: it may have arrived (${result.why})")
    is PublishResult.Failed -> println("it never left: ${result.why}")
}
```

- `Acked`: the broker has it (PUBACK, or PUBREC at QoS 2).
- `SentNoAck`: it was written and nothing came back. It may have arrived, so sending it again may send it twice.
- `Failed`: it never left, or the broker refused it. Sending it again cannot duplicate it.

A publish made while the link is down waits in the client and leaves when a link is up. QoS 0 is never queued:

```kotlin region=publishQos0
val topic = TopicName.of("sensors/7/temp")
when (val result = mqtt.publishAtMostOnce(topic, "21.5".toReadBuffer())) {
    Qos0PublishResult.Sent -> println("written to the link")
    is Qos0PublishResult.Failed -> println("not written: ${result.why}")
}
```

To take a publish back, ask for a handle. `cancel()` says whether it was in time:

```kotlin region=cancel
val topic = TopicName.of("sensors/7/temp")
val handle = mqtt.publishTracked(topic, "21.5".toReadBuffer(), Confirmed.ExactlyOnce)
when (handle.cancel()) {
    Cancellation.Cancelled -> println("nothing of it was written, and nothing will be")
    Cancellation.TooLate -> println("it is on its way; await() says how it ended")
}
```

## Subscribe

The subscription lives as long as the block. When the block ends, the filter is unsubscribed. The message is valid inside
`readEach`; copy what you need to keep. The acknowledgement leaves after your code for the message has returned.

```kotlin region=subscribe
val result =
    mqtt.subscribe(TopicFilter.of("sensors/+/temp"), QoS.AtLeastOnce) {
        readEach { message ->
            println(message.payload.readText(message.payload.remaining(), Charset.UTF8))
        }
    }
if (result !is SubscribeResult.Acked) println("not subscribed: $result")
```

## Keep the session

Give the client a store and it keeps its session: the publishes that are not finished, the subscriptions, and the messages nobody
could handle yet. A later client with the same store, broker and client id goes on where this one stopped. The client's type changes
with the store: its publishes can now answer `QueuedInStore`, and the compiler asks you to handle it.

```kotlin region=store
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
```

The store that ships is in memory: it outlives the client and not the process. A store that is refused is an error you see, never
a silent start without one.

## Over WebSocket

MQTT goes in binary WebSocket messages with the subprotocol `mqtt`. Put the WebSocket on a TCP transport, and the result is a
transport like any other. For `wss`, give the TCP transport a `TlsConfig` where the sample has `ClientTls.Plaintext`.

```kotlin region=websocket
val request = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt)
val tcp = TcpConnection.transport(Dial("broker.example.com", Port(80)), ClientTls.Plaintext, config = config)
val mqtt =
    connectMqtt(WebSocket.over(tcp, request), Mqtt311Connect("sensor-7"))
        .fold({ it }, { error("not opened: $it") })
```

## Over a QUIC stream

One QUIC connection, and MQTT on one of its bidirectional streams. After a lost link the client opens the next stream on the same
connection. The broker must speak MQTT on a QUIC stream (EMQX does) and agree on the ALPN `mqtt`.

```kotlin region=quic
val connection =
    connectQuic(Quiche, Dial("broker.example.com", Port(14567)), Alpn("mqtt"))
        .fold({ it }, { error("not connected: $it") })
val mqtt =
    connectMqtt(connection.streamTransport(), Mqtt311Connect("sensor-7"))
        .fold({ it }, { error("not opened: $it") })
```

## Modules

| Module | What it is |
|---|---|
| `mqtt-core` | Topic names and filters, QoS, keep alive, session policy. No coroutines, no sockets. |
| `mqtt-v311`, `mqtt-v5` | The CONNECT settings, reason codes and properties of each version. |
| `mqtt-machine` | The client, the protocol machines, the in-memory store. Sans-io: bytes and time in, bytes out. |
| `mqtt-testkit` | The contract suites that a client machine or a store engine runs. |
| `mqtt-wire` | The packet codecs, generated from schemas. Internal to `mqtt-machine`. |

Not published: `mqtt-ksp` (generates an interface from `@MqttApi`), `mqtt-ksp-e2e`, the benchmarks and the footprint probes.

## Platforms

The tests run on the JVM, Android (on the host), Node.js (`js` and `wasmJs`), macOS, iOS simulator and Linux x64. QUIC needs a
platform that has it: not Node.js, not a browser. A browser has no sockets, so the tests that need one are left out there, and
the build file says so next to each.

## Build

```bash
./gradlew jvmTest                 # JVM
./gradlew jsNodeTest              # Node.js
./gradlew wasmJsNodeTest          # wasmJs on Node.js
./gradlew testDebugUnitTest       # Android, on the host
./gradlew macosArm64Test          # needs a Mac
./gradlew iosSimulatorArm64Test   # needs a Mac
./gradlew linuxX64Test            # on Linux
./gradlew ktlintCheck checkKotlinAbi
```

`BrokerEndToEndTest` needs a real broker and is skipped without one: start mosquitto with
`mosquitto -c .github/mosquitto/broker-tests.conf` and add `-PmqttBroker=127.0.0.1:1883`.

The code in this file is in `mqtt-machine/src/socketsTest/kotlin/com/ditchoom/mqtt/docs/ReadmeSamples.kt`, and a test fails when the
two differ. The project website is at <https://ditchoom.github.io/mqtt/>.

## License

MIT. See [LICENSE](LICENSE).
