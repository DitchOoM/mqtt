---
title: Migration
---

# Migration

The code blocks under the older headings (5.0 and 2.x to 3.0.0) show APIs that no longer exist, so they are plain text and are not compiled.

## 5.0.0-alpha21: socket's new shape, publish results, addresses

This library moves to socket 5.0.0-alpha21 and buffer 7.0.0-alpha15. What an app changes:

| Before | Now |
|--------|-----|
| `TcpConnection.transport(dial, config)` | `TcpConnection.transport(dial, ClientTls.Plaintext, config = config)`; TLS is always written, with `ClientTls.Plaintext` or a `TlsConfig`. `bindTcp(at, ServerTls.Plaintext, ...)` on the server side. |
| `connectMqtt(TcpConnection.transport(Dial("h", 1883), config), connect)` | `connectMqtt("mqtt://h", connect)`; `mqtts://` is TLS. A connection of your own still goes in: `connectMqtt(transport, connect)`. |
| `connectMqtt(...)`: `Outcome<Mqtt>` | `Outcome<Mqtt<PublishResult.Settled>, MqttNotOpened>`: `OwnerEnded`, `BadAddress` (text that is no address), `MqttStoreRefused` (with a store) |
| `Mqtt` / `Mqtt5` as a type | `Mqtt<PublishResult.Settled>` / `Mqtt5<PublishResult.Settled>` (no store), `Mqtt<PublishResult>` (with a store), `Mqtt<*>` for either |
| `MqttStore` passed as the last argument | `connectMqtt(address, connect, store)`: the store is the third argument and decides the client's type |
| `PublishResult.NotSent`, `PublishResult.Refused` | `PublishResult.Failed(why)`; a broker refusal is `Failed(PublishRefused(code))` (`.reason5` reads the 5.0 code) |
| `PublishResult.StillStored` | `PublishResult.QueuedInStore`, only on a client with a store |
| `Qos0PublishResult.NotSent` | `Qos0PublishResult.Failed` |
| `PublishHandle` | `PublishHandle<PublishResult.Settled>` (or `<PublishResult>` with a store) |
| `PublishState.Open.Written`, `RequestState.Open.Written` | `Sent` |
| `handle.takeBack()`: `Retraction.TakenBack` / `TooLate` | `handle.cancel()`: `Cancellation.Cancelled` / `TooLate`; its failure is `PublishCancelled` (was `PublishTakenBack`) |
| `Topic.parse` and friends: `Outcome<TopicName>` | `Outcome<TopicName, InvalidTopic>` |
| `@MqttApi` functions returning `PublishResult` | `PublishResult.Settled` (or `PublishResult` and a `Mqtt<*>` client); one interface cannot ask for both |

Addresses: `mqtt://host[:port]` is clear text (default 1883), `mqtts://host[:port]` is TLS (default 8883), `[::1]` for IPv6, the scheme in
any case, nothing else. A user or password in the address, a path, a query, a fragment, a percent sign or an unbracketed IPv6 literal with a
port is refused with a named `BadMqttAddress`. The login is `Mqtt311Connect.withCredentials(...)` / `Mqtt5Connect`. The port never decides
about TLS: `mqtt://h:8883` is clear text. `MqttAddress.secure(dial, tls)` and `MqttAddress.parse(text)` build one by hand.

## 5.0: one set of MQTT models

5.0 ships one stack: `mqtt-core`, `mqtt-v311`, `mqtt-v5`, `mqtt-wire` and `mqtt-machine`. The codecs are the ones generated in
`mqtt-wire` (`Mqtt5Publish`, `Mqtt311ConnAck`, ... in `com.ditchoom.mqtt.wire`); `mqtt-v311` and `mqtt-v5` hold the typed model
(reason codes, properties, `Mqtt5Connect` and the other connection settings, subscription options) and no packet codec: the
hand-written codecs they once had are test code (`src/commonTest/.../reference`), the parity reference the generated codecs
are held to, and are not published. The three model modules are
gone from the build and are no longer published: `mqtt-base-models` (`models-base`), `mqtt-4-models` (`models-v4`) and
`mqtt-5-models` (`models-v5`). Their topic types, reason codes and malformed-packet tests live in the lean stack.

| Before | Now |
|--------|-----|
| `com.ditchoom.mqtt.controlpacket.TopicName` / `TopicFilter` / `Topic` (`mqtt-base-models`) | `com.ditchoom.mqtt.TopicName` / `TopicFilter` / `Topic` (`mqtt-core`) |
| `PublishMessageV4`, `ControlPacketV5.Publish` and the other `ControlPacket` classes | `Mqtt311Publish` / `Mqtt5Publish` and the other generated codecs in `mqtt-wire`; the machine takes typed arguments |
| `mqtt5.controlpacket.format.ReasonCode` enum (`mqtt-5-models`) | `com.ditchoom.mqtt.v5.ReasonCode` objects, grouped by packet (`PubAckReason`, `SubAckReason`, ...); the spec byte table is `ReasonCodeTableTest` |
| `ControlPacketV4Codec`, `ControlPacketV5Codec`, `decodeAggregating` | `MqttFrames.peek` (`Mqtt311Frames` / `Mqtt5Frames` in `mqtt-wire`), then the packet's `head` / `decode`; or `Wire311` / `Wire5` in the machine |
| `Persistence`, `InMemoryPersistence`, `MqttBroker`, `WillConfig` | dropped with the 4.x client; the machine's session handoff (`Handoff`) carries what a restart needs |
| `isMalformedWireException`, `mappingMalformedWire` | dropped: decoders return a typed failure (`Outcome`), nothing is classified from an exception |
| `publish(topic: String, ...)`, `MqttSubscribe(filter: String, ...)` | `publish(TopicName.of("a/b"), ...)`, `MqttSubscribe(TopicFilter.of("a/+"), ...)` |
| `message.topic()`, `Mqtt*PublishHead.topic(input)` (a `String`) | `message.topic` / `head.withTopic(input) { lent -> ... }`: a `LentTopicName`, valid until the block or handler returns |
| v5 PUBLISH `topic` + a `topicAlias` property | the machine keeps the server's Topic Aliases per connection (up to our CONNECT's Topic Alias Maximum, 0 by default: none) and `message.topic` is the resolved name; an alias past the maximum closes the link with 0x94, an alias nothing set with 0x82. Nothing is sent with an alias |
| `TopicName.fromOrThrow("a/b")`, `TopicFilter.fromOrThrow("a/+")` | `TopicName.of("a/b")`, `TopicFilter.of("a/+")` (literals and tests; throw `InvalidTopicException`) |
| `TopicName.fromOrNull(text)`, `Topic.fromOrThrow(text, Topic.Type.Name)` | `TopicName.parse(text)`: `Outcome<TopicName>`; its failure is `InvalidTopic(problem)` |
| `Topic.matches(other)` between any two topics, and the `Level` tree | `TopicFilter.matches(name)` only. A wildcard first level no longer matches a name starting with `$` (4.7.2). |
| Jazzer fuzz targets for the old decoders | Jazzer targets for the generated decoders (`mqtt-wire` `DecoderFuzzTest`, opt-in with `-PfuzzTests`, `JAZZER_FUZZ=1` to fuzz), and the seeded fuzz tests (`Mqtt311FuzzTest`, `Mqtt5FuzzTest`, the `mqtt-wire` parity fuzz), run in the Fuzz workflow |

`TopicName` and `TopicFilter` hold the topic's UTF-8 bytes, not a `String` and a level tree. Making one validates it in
one pass (well-formed UTF-8, no U+0000, 1 to 65535 bytes, no wildcard in a name, `+` and `#` only as whole levels, `#`
only last), so a value that exists is valid. A malformed topic on the wire is refused while decoding with a typed
`InvalidText` failure (a protocol error), never thrown. Equality, `hashCode`, `startsWith` and `matches` work on the
bytes; `toString()` builds text only when asked and caches it.

The old tree wrongly matched `a/#` against `b`; the byte-wise matcher does not.

To read a received topic without copying it, lend the bytes:

```text
val hits =
    TopicName.lend(buffer, at, length, invalid = { problem -> 0 }) { lent ->
        subscriptions.count { it.matches(lent) } // no allocation; `lent` is valid only in this block
    }
val kept: TopicName = TopicName.lend(buffer, at, length, { error("$it") }) { it.owned() } // one copy, outlives the block
```

A `LentTopicName` carries a lease number that is checked on every use: any use after its block (or after the message
handler returns) throws `LentTopicAfterScope`, even when the bytes underneath were reused.

## 2.x to 3.0.0

3.0.0 replaces the MQTT-specific connection options and transport seam with socket's `Transport`. You
describe how to reach a broker with an [`MqttEndpoint`](./core-concepts/connection-options.md) and pass
it to `MqttClient.start`. Any socket `Transport` works: TCP, TLS, WebSocket, QUIC, WebTransport,
`FallbackTransport`, or your own. See [Transports](./recipes/transports.md).

### Removed and replaced APIs

| 2.x | 3.0.0 |
|-----|-------|
| `MqttConnectionOptions` | `com.ditchoom.mqtt.client.MqttEndpoint` |
| `MqttConnectionOptions.SocketConnection(host, port)` | `MqttEndpoint(host, port)` |
| `tlsEnabled = true` | `config = TransportConfig.tlsDefault()` |
| `tlsVerifyCerts`, `tlsVerifyHostname`, `tlsAllowExpired`, `tlsAllowSelfSigned` | `TlsConfig(verifyCertificates, verifyHostname, allowExpiredCertificates, allowSelfSigned)` in `config.tls` |
| `connectionTimeout` | `config.connectTimeout` (transport handshake) and `MqttEndpoint.connackTimeout` (CONNACK wait) |
| `readTimeout`, `writeTimeout` | None. Reads always use `ReadPolicy.UntilClosed`; writes follow `config.writePolicy`. |
| `MqttConnectionOptions.WebSocketConnectionOptions` | `MqttEndpoint(transport = WebSocketTransport(...))` from `com.ditchoom:websocket-tcp` |
| `MqttConnectionOptions.QuicConnectionOptions` | `MqttEndpoint(transport = QuicTransport(QuicOptions(...)))` from `com.ditchoom:socket-quic-default` |
| `MqttConnectionOptions.WebTransportConnectionOptions` | `MqttEndpoint(transport = WebTransportTransport(path))` from `com.ditchoom:socket-webtransport` |
| `persistence.addBroker(connectionOp, connectionRequest)` | `persistence.addBroker(connectionRequest)`, plus `endpoint` on `MqttClient.start` |
| `persistence.addBroker(listOf(a, b), connectionRequest)` | `persistence.addBroker(connectionRequest)`, plus `endpoint = a, failover = listOf(b)` on `MqttClient.start` |
| `MqttBroker.connectionOps` | None. Endpoints are passed to `start` and are not stored. |
| `MqttTransport`, `TcpMqttTransport`, `WebSocketMqttTransport`, `QuicMqttTransport`, `WebTransportMqttTransport` | A socket `Transport` on the endpoint |
| `MqttTransportResolver`, `DefaultMqttTransportResolver` | None. Choose the transport per endpoint. |
| `defaultSingleConnection(...)` | None. The client dials the endpoint itself. |
| `MqttClient.start(..., connectSingle = ...)` | `MqttClient.start(..., endpoint = MqttEndpoint(host, port, transport = yourTransport))` |
| `MqttCodec` (public) | Internal. The client frames MQTT on the transport's byte stream. |

### TCP

Before:

```text
val connection = MqttConnectionOptions.SocketConnection(host = "broker.example.com", port = 1883)
val broker = persistence.addBroker(connection, connectionRequest)
val client = MqttClient.start(scope = scope, broker = broker, persistence = persistence)
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint

val broker = persistence.addBroker(connectionRequest)
val client =
    MqttClient.start(
        scope = scope,
        broker = broker,
        persistence = persistence,
        endpoint = MqttEndpoint("broker.example.com", 1883),
    )
```

### TLS

In 2.x, TLS was on by default for port 8883 (443 for WebSocket). In 3.0.0 the port has no effect:
TLS is on only when `config.tls` is set.

Before:

```text
val secure = MqttConnectionOptions.SocketConnection(host = "broker.example.com", port = 8883)

val selfSigned =
    MqttConnectionOptions.SocketConnection(
        host = "localhost",
        port = 8883,
        tlsVerifyCerts = false,
        tlsVerifyHostname = false,
        tlsAllowSelfSigned = true,
    )
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig

val secure = MqttEndpoint("broker.example.com", 8883, config = TransportConfig.tlsDefault())

val selfSigned =
    MqttEndpoint(
        host = "localhost",
        port = 8883,
        config =
            TransportConfig.LOW_LATENCY.copy(
                tls = TlsConfig(verifyCertificates = false, verifyHostname = false, allowSelfSigned = true),
            ),
    )
```

### Timeouts

Before:

```text
val connection =
    MqttConnectionOptions.SocketConnection(
        host = "broker.example.com",
        port = 1883,
        connectionTimeout = 5.seconds,
        readTimeout = 30.seconds,
    )
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.TransportConfig
import kotlin.time.Duration.Companion.seconds

val endpoint =
    MqttEndpoint(
        host = "broker.example.com",
        port = 1883,
        config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 5.seconds),
        connackTimeout = 5.seconds,
    )
```

There is no read timeout. An idle session is not an error; the MQTT keep-alive detects a dead
connection.

### WebSocket

Add `com.ditchoom:websocket-tcp:2.1.1`. `mqtt-client` no longer brings it.

Before:

```text
val ws =
    MqttConnectionOptions.WebSocketConnectionOptions(
        host = "broker.example.com",
        port = 443,
        websocketEndpoint = "/mqtt",
        protocols = listOf("mqtt"),
    )
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.TransportConfig
import com.ditchoom.websocket.tcp.WebSocketTransport

val wss =
    MqttEndpoint(
        host = "broker.example.com",
        port = 443,
        transport = WebSocketTransport(websocketEndpoint = "/mqtt", protocols = listOf("mqtt")),
        config = TransportConfig.tlsDefault(),
    )
```

`websocket-tcp` needs a TCP socket, so it does not run in the browser. In the browser, use
WebTransport or a custom `Transport`.

### QUIC

Add `com.ditchoom:socket-quic-default:4.26.0`. `mqtt-client` no longer brings it.

Before:

```text
val quic =
    MqttConnectionOptions.QuicConnectionOptions(
        host = "broker.example.com",
        port = 14567,
        alpnProtocols = listOf("mqtt"),
    )
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicTransport

val quic =
    MqttEndpoint(
        host = "broker.example.com",
        port = 14567,
        transport = QuicTransport(QuicOptions(alpnProtocols = listOf("mqtt"), streamReadPolicy = ReadPolicy.UntilClosed)),
    )
```

`tlsVerifyCerts = false` becomes `QuicOptions.Default.withPeerVerification(PeerVerification.Skipped)`. See
[Transports](./recipes/transports.md#quic-experimental) for why `streamReadPolicy = ReadPolicy.UntilClosed` matters.

### WebTransport

Add `com.ditchoom:socket-webtransport:4.26.0`. `mqtt-client` no longer brings it.

Before:

```text
val wt =
    MqttConnectionOptions.WebTransportConnectionOptions(
        host = "broker.example.com",
        port = 443,
        endpoint = "/mqtt",
    )
```

After:

```text
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.webtransport.WebTransportTransport

val wt = MqttEndpoint("broker.example.com", 443, transport = WebTransportTransport(path = "/mqtt"))
```

### Failover

Before:

```text
val broker =
    persistence.addBroker(
        listOf(
            MqttConnectionOptions.SocketConnection(host = "primary.example.com", port = 8883),
            MqttConnectionOptions.SocketConnection(host = "fallback.example.com", port = 1883),
        ),
        connectionRequest,
    )
val client = MqttClient.start(scope = scope, broker = broker, persistence = persistence)
```

After:

```text
val broker = persistence.addBroker(connectionRequest)
val client =
    MqttClient.start(
        scope = scope,
        broker = broker,
        persistence = persistence,
        endpoint = MqttEndpoint("primary.example.com", 8883, config = TransportConfig.tlsDefault()),
        failover = listOf(MqttEndpoint("fallback.example.com", 1883)),
    )
```

Code that read `broker.connectionOps` must keep its endpoint list itself. Endpoints are no longer
stored in persistence, so pass them each time you call `start`.

### Custom transports

Before, a custom transport was an `MqttTransport`, an `MqttTransportResolver`, or a `connectSingle`
lambda that returned a `Connection<ControlPacket>` built with `MqttCodec`:

```text
val client =
    MqttClient.start(
        scope = scope,
        broker = broker,
        persistence = persistence,
        connectSingle = { scope, options, codecForTopic -> myConnection(scope, options, codecForTopic) },
    )
```

After, implement socket's `Transport`, which returns a plain `ByteStream`. The client does the MQTT
framing:

```text
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.mqtt.client.MqttEndpoint
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.transport.Transport

class MyTransport : Transport {
    override suspend fun connect(
        hostname: String,
        port: Int,
        config: TransportConfig,
    ): ByteStream = openMyStream(hostname, port, config)
}

val client =
    MqttClient.start(
        scope = scope,
        broker = broker,
        persistence = persistence,
        endpoint = MqttEndpoint("broker.example.com", 1883, transport = MyTransport()),
    )
```

To route the same endpoint over several transports (for example QUIC, then WebSocket), use
`FallbackTransport` in place of a custom resolver.

### Dependencies

- `mqtt-client` exposes `com.ditchoom:socket` as an `api` dependency, so `TcpTransport`,
  `FallbackTransport`, `TransportConfig` and `TlsConfig` are available without another dependency.
- `mqtt-client` no longer depends on `websocket`, `socket-quic-default` or `socket-webtransport`. Add
  the ones you use:

```text
dependencies {
    implementation("com.ditchoom:mqtt-client:3.0.0")
    implementation("com.ditchoom:websocket-tcp:2.1.1")
    implementation("com.ditchoom:socket-quic-default:4.26.0")
    implementation("com.ditchoom:socket-webtransport:4.26.0")
}
```

- Built with Kotlin 2.4.21, socket 4.26.0 and buffer 6.30.9.
- Android `minSdk` is now **23**, and the library is compiled against SDK 37.

### Publishing and QoS changes

- QoS 1/2 `publish` suspends while the client is offline, until a session exists and the send quota
  has room.
- The send quota is min(`InFlightLimit`, the CONNACK's Receive Maximum). It is read again on every
  connection. See [Quality of Service](./recipes/quality-of-service.md#send-quota).
- `PublishResult.QoS1.packetId` and `PublishResult.QoS2.packetId` are now a `PacketId` value class
  instead of `Int`. Use `packetId.value` for the number.
- `QoS1State` and `QoS2State` have a new terminal state, `SessionDiscarded`: the broker started a fresh
  session before acknowledging, and the message will not be resent. Code that waits only for
  `Acknowledged` or `Complete` should also stop on `SessionDiscarded`, and exhaustive `when`
  expressions need a new branch.

## Earlier releases

This release modernizes the dependency stack and simplifies the client. Here is what changed and what
you need to update.

### Dependency bumps

- **buffer 6** (with `buffer-codec` / `buffer-flow`), **socket 3.6.x**, **Kotlin 2.4.0**.
- The TCP path is rebuilt on socket's new transport API. Update your dependency versions to the latest
  on [Maven Central](https://search.maven.org/artifact/com.ditchoom/mqtt-client) — see
  [Getting Started](./getting-started.md) for the coordinates.
- `minSdk` for the base module is now **21** (buffer 6 requires it on Android).

### In-process client replaces the service / AIDL architecture

The old `MqttService` / AIDL (Android bound-service, foreground-service IPC) architecture is **removed**
in favor of the flat, in-process [`MqttClient`](./core-concepts/mqtt-client.md).

- **Was:** bind to a service, drive it over IPC.
- **Now:** create a `Persistence`, `addBroker`, and call `MqttClient.start(...)` directly, in your own
  coroutine scope — the same on every platform, [Android](./platforms/android.md) included. See the
  [Getting Started](./getting-started.md) loop.

### Typed `Codec<P>` publish / subscribe

`publish`, `subscribe`, and `observe` are now generic over a payload type `P` with a `Codec<P>`,
replacing the raw-bytes-only surface.

- For raw bytes, use `OpaquePublishPayloadCodec` (or the untyped `publish` overload that takes a
  `ReadBuffer`).
- For typed payloads, pass your own `Codec<P>` — hand-written or KSP-generated via buffer's
  `@ProtocolMessage`. See [Typed payloads](./recipes/typed-payloads.md).

### The transport seam

Transports now live behind a composable `MqttTransport` seam selected by the
[`MqttConnectionOptions`](./core-concepts/connection-options.md) subtype and an `MqttTransportResolver`.

- **TCP** and **WebSocket** are fully supported.
- **QUIC** and **WebTransport** are implemented but experimental (single-stream; not broker-tested).
- Custom transports plug in via a resolver or the `connectSingle` hook on `MqttClient.start`.

See [Transports](./recipes/transports.md) for the full status table and caveats.
