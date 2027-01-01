---
title: Reconnecting
---

# Reconnecting

You never call "reconnect". A link that ends leaves the client, its subscriptions and its queued publishes in place, and the client dials
again by its plan. `Mqtt.state` is `Waiting` while it does.

## The plan

`MqttSettings.reconnect` decides. The default, `MqttReconnect.Default`, backs off exponentially within a budget of 30 dials a minute, and
dials again after:

- a lost link, a missed deadline, a server DISCONNECT;
- an overrun bound on 3.1.1 (the server redelivers);
- a CONNACK refused for a reason that may pass: server unavailable or busy, quota or connection rate exceeded.

It gives up on a CONNACK whose reason does not pass (bad credentials, a banned or refused client id), on a protocol violation and on our own
close. Every failure has a `kind`, and `kind.retry` says whether the same call may work.

```kotlin region=settings
val settings =
    MqttSettings.Default
        .withConnAckWithin(5.seconds)
        .withCloseWithin(2.seconds)
val mqtt =
    connectMqtt("mqtt://broker.example.com", Mqtt311Connect("sensor-7"), settings)
        .fold({ it }, { error("not opened: $it") })
```

## What a reconnect does to messages

- A QoS 1 or 2 publish made while the link is down waits and leaves when a link is up, also when the call that made it is cancelled.
  QoS 0 is never queued: it answers `Failed` at once.
- An unfinished QoS 1 or 2 publish is sent again after the link is back, as long as the broker kept the session. If it did not
  (Session Present 0), the publish is `Failed(SessionDiscarded)`: the broker has a new session and the message is not sent again.
- A network change can speed a redial: a `TransportConfig` with `withNetworkMonitor { ... }` (socket's `transport-network`) makes the client
  dial at once instead of waiting out the backoff. It is a hint, never a reason to close a link.

## Failover across brokers

The client dials the one address it was given. To fall back to another broker, open a second client on the other address when the first
gives up (`state` is `Closed`), or give `connectMqtt` a `Transport` of your own that tries your list of addresses.
