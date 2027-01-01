---
sidebar_position: 2
title: Getting Started
---

# Getting Started

## Install

```kts
dependencies {
    implementation("com.ditchoom:mqtt-machine:4.0.0-alpha01")
}
```

`mqtt-machine` brings `mqtt-core`, `mqtt-v311`, `mqtt-v5` and socket's TCP and TLS transport. This stack is an alpha, published beside the stable
3.0.0 (`mqtt-client`, the old client): a build receives `4.0.0-alpha01` only when it names that version. It is built on socket `5.0.0-alpha21`, buffer `7.0.0-alpha15` and Kotlin `2.5.0`, and
the JVM build uses JDK 21. For WebSocket and QUIC add the module that makes them;
see [Transports](./recipes/transports.md).

## Connect, subscribe, publish

```kotlin region=gettingStarted
connectionScope {
    val mqtt =
        connectMqtt("mqtt://test.mosquitto.org", Mqtt311Connect("my-client"))
            .fold({ it }, { error("not opened: $it") })
    mqtt.subscribe(TopicFilter.of("test/+"), QoS.AtLeastOnce) {
        val sent = mqtt.publish(TopicName.of("test/123"), "hello".toReadBuffer(), Confirmed.AtLeastOnce)
        check(sent is PublishResult.Acked) { "not acknowledged: $sent" }
        read { message -> message.payload.readText(message.payload.remaining(), Charset.UTF8) }
            .fold({ println("received: $it") }, { println("the subscription ended: $it") })
    }
}
```

- `connectionScope` is the owner. When its block returns, the client says DISCONNECT and the link closes.
- `connectMqtt` answers at once; it dials in the background. It fails only when the address is no address, the scope is ending or a
  store was refused.
- `subscribe` runs its block while the subscription lives. Leaving the block unsubscribes.
- `publish` answers how far the message got: `Acked`, `SentNoAck` or `Failed`. See [Quality of service](./recipes/quality-of-service.md).

## MQTT 5.0

Use `connectMqtt5` and `Mqtt5Connect`. The client is an `Mqtt5`, which is an `Mqtt` with the 5.0 verbs (requests and responses, for one).

```kotlin region=version5
val mqtt =
    connectMqtt5("mqtt://broker.example.com", Mqtt5Connect("sensor-7"))
        .fold({ it }, { error("not opened: $it") })
```

## TLS

`mqtts://` is TLS, and nothing else decides it: a port never does. The login goes in the CONNECT, never in the address.

```kotlin region=connectTls
val login =
    Mqtt311Connect("sensor-7")
        .withCredentials(Mqtt311Credentials.UsernameAndPassword("sensor", "secret".toReadBuffer()))
val mqtt =
    connectMqtt("mqtts://broker.example.com", login)
        .fold({ it }, { error("not opened: $it") })
```

See [Addresses and settings](./core-concepts/connection-options.md).

## Next

- [The client](./core-concepts/mqtt-client.md)
- [Transports](./recipes/transports.md): WebSocket, a QUIC stream, your own
- [Stores](./core-concepts/persistence.md): keep the session
