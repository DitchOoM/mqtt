---
title: Transports
---

# Transports

The client runs on a `Transport` of socket (`com.ditchoom.sansio.Transport`): something the client can run again and again, which
pumps bytes both ways. The client frames MQTT on it the same way whatever carries it. `mqtt-machine` depends on no transport except TCP
and TLS, for `mqtt://` and `mqtts://`. For the others you add socket's module and pass the transport to `connectMqtt`.

| Carrier | Where it comes from | Tested here on |
|---|---|---|
| TCP, TCP and TLS | `mqtt://`, `mqtts://`, or `TcpConnection.transport(...)` (`com.ditchoom:tcp`, brought by `mqtt-machine`) | every platform that has sockets, and socket's fake network |
| WebSocket | `WebSocket.over(below, request)` (`com.ditchoom:websocket`) | every target that module has (not wasmJs): the fake network and the system's sockets |
| One QUIC stream | `connection.streamTransport()` (`com.ditchoom:quic-quiche`) | JVM, Android host and Apple; not Node.js and not a browser, which have no QUIC |

The same five tests run on each carrier (`TransportSetTests`): connect; publish at the three QoS and hear them back; a kept session
that comes back with what waited; a server that closes the link; a link that is lost. Where a platform has no sockets or no QUIC, the
class is left out in `mqtt-machine/build.gradle.kts`, with its reason next to it.

## WebSocket

MQTT goes in binary WebSocket messages with the subprotocol `mqtt` (MQTT 3.1.1 and 5.0, section 6). `WebSocket.over` takes any
transport as the one below it, so the same lines make `ws` and `wss`: give the TCP transport `ClientTls.Plaintext` or a `TlsConfig`.
Brokers usually serve it on a path such as `/mqtt`.

```kotlin region=websocket
val request = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt)
val tcp = TcpConnection.transport(Dial("broker.example.com", Port(80)), ClientTls.Plaintext, config = config)
val mqtt =
    connectMqtt(WebSocket.over(tcp, request), Mqtt311Connect("sensor-7"))
        .fold({ it }, { error("not opened: $it") })
```

Add `com.ditchoom:websocket` at socket's version. It has no wasmJs target.

## One QUIC stream

One QUIC connection, and MQTT on a bidirectional stream of it. Every time the client dials again it opens the next stream of the same
connection; if the connection ended, the run answers how it ended. MQTT over QUIC is not standardized; EMQX speaks it, with the ALPN `mqtt`.

```kotlin region=quic
val connection =
    connectQuic(Quiche, Dial("broker.example.com", Port(14567)), Alpn("mqtt"))
        .fold({ it }, { error("not connected: $it") })
val mqtt =
    connectMqtt(connection.streamTransport(), Mqtt311Connect("sensor-7"))
        .fold({ it }, { error("not opened: $it") })
```

Add `com.ditchoom:quic-quiche` at socket's version. Certificates are checked as socket's `QuicClientOptions` say (`withCertificateCheck`); by
default as the system does. On the JVM the natives of the host come from `quic-quiche-natives-*`. A platform with no QUIC answers a
refusal when the connect is made, and nothing is dialled.

## A transport of your own

Implement `Transport` (it is in socket's `EngineApi`: the engine seam), or stack a carrier on one, as `WebSocket.over` does. A test
that needs no socket runs the same client on socket's `FakeNetwork` (`com.ditchoom:testkit`, virtual time): see
`TcpOverTheFakeNetworkTests` in `mqtt-machine/src/commonTest/.../transports`.

## Testing another carrier

`MiniBroker` in that folder is a small MQTT 3.1.1 broker for the transport tests. It takes a `BrokerWire`, which is one byte connection
as the broker's side sees it (bytes in, bytes out, close, abort). `TcpWire` is one, `WebSocketServerWire` upgrades another, and the QUIC
test wraps a stream. A new carrier is a new `BrokerWire` and a `Ground`, and the five tests run on it.
