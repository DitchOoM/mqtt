---
title: Stores
---

# Stores

A store keeps the session when the client is gone. It is the third argument of `connectMqtt`, after the CONNECT.

## Without a store

`MqttStore.None` is the default. Nothing outlives the client: a message is held and acknowledged once its handler is done, and
`close()` ends the session at the broker. Publishes answer `PublishResult.Settled`.

## With a store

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

A store keeps the QoS 1 and 2 publishes that are not finished, the subscriptions, and the received messages nobody could handle yet.
The next client with the same store, broker and client id goes on where this one stopped, however it ended.

- `close()` means away: the broker keeps the session and queues for it. `endSession()` ends it for good (see [The client](./mqtt-client.md#ending)).
- A publish is stored before it is sent. `Failed` still means it never leaves. `QueuedInStore` means a later run may send it, and
  you must not publish it again. The type of the client says it can happen.
- A QoS 2 message is handled once across runs, with one exception: the process ends after a handler began and before "handled" was stored.
  What must not happen twice belongs in one transaction with a key of the message, on your side.
- A message for a subscription nobody has made yet waits, in order, and holds no other topic. `Mqtt.kept` shows what the store holds,
  `MqttStoreNearlyFull` warns the observer, and `KeptSession.drop` ends it.
- One client at a time: a second one is refused (`StoreFailure.InUse`). A store that cannot be opened is `MqttStoreRefused`, never a silent
  start without one. `discardSession` destroys a session that cannot be opened, for good, when you say so.

## What ships

`MqttStore.inMemory(broker)` is the store of this library. It outlives the client and not the process, and it is available on every
platform. `bounds` limits what it holds (64 MiB of messages by default) and `warnAt` says when the observer is warned.

A store that survives the process is an engine behind `MqttStore.Kept`. The engine seam is `MqttEngineApi`, and `mqtt-testkit` has the contract
suite (`StoreEngineContract`) that an engine runs. This library has no durable engine yet; the SQLDelight persistence of 3.x is gone.
