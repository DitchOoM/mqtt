---
title: The client
---

# The client

`Mqtt<R>` is one session: one client id at one broker. You get it from `connectMqtt` (3.1.1) or `connectMqtt5` (5.0), which open it on
a `ConnectionScope`. `R` is what a publish answers, and it is decided by what you passed in: without a store `PublishResult.Settled`,
with one `PublishResult` (it also has `QueuedInStore`). `Mqtt<*>` is either.

## Opening

There are two forms of each call. The plain form answers the client at once; the block form runs a block on it and ends it with the
block. Both take an address (`"mqtt://host"`, an `MqttAddress`) or a `Transport` of your own, then the CONNECT, then, in this order,
a store and `MqttSettings`.

The open answers `MqttNotOpened`: `BadAddress` (text that is no address), `OwnerEnded` (the scope was ending, nothing was dialled) or
`MqttStoreRefused`.

## Watching it

```kotlin region=watch
val live = mqtt.connection.first { it is MqttConnection.Connected }
println("connected, the broker says the session is: ${(live as MqttConnection.Connected).session}")
mqtt.close()
mqtt.state.first { it is SessionState.Closed }
```

- `state` is the session's life: `Idle`, `Connecting`, `Live`, `Waiting` (to dial again), `Closing`, `Closed`.
- `connection` says whether a link is accepted and what the broker holds of the session (`BrokerSession.Kept` or `Fresh`). A
  subscription never reports missed messages; a lost session shows here.
- `outgoing()` lists the QoS 1 and 2 publishes that are not finished, and `outgoingCount` and `outgoingBytes` count them without building the list.
- `handlerFailures` tells of a handler that threw or ran too long. Its message was acknowledged with a failure and is not redelivered.

## Publishing and subscribing

- `publish`, `publishAtMostOnce` and `publishTracked`: [Quality of service](../recipes/quality-of-service.md).
- `subscribe`: the block form of the [Readme](https://github.com/DitchOoM/mqtt#subscribe). A message is valid inside the block that reads it;
  it is lent, so copy what you keep.
- Payloads that are values: [Typed payloads](../recipes/typed-payloads.md).

## Ending

`close()` ends this client and not its owner. It says DISCONNECT and does not reconnect. With a store it means "away": the broker keeps
the session. `endSession` is the other way, for a user who logs out:

```kotlin region=leave
when (val end = mqtt.endSession(5.seconds)) {
    is SessionEnd.Ended -> println("the session is gone here and at the broker, or may remain there: $end")
    else -> println("it was over already: $end")
}
```

`endSession` empties the store first and then tells the broker (on 3.1.1, which has no way to say it, with a short second connection). If
the broker cannot be told in time, the answer says the session may remain at the broker.

Every call is safe from any thread, the main thread included. Nothing blocks.
