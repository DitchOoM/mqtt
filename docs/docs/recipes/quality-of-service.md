---
title: Quality of Service
---

# Quality of Service

MQTT defines three delivery guarantees, chosen per call:

- **`publishAtMostOnce`** (QoS 0): fire-and-forget; no acknowledgement, no retry.
- **`publish(..., Confirmed.AtLeastOnce)`** (QoS 1): the message is delivered at least once; duplicates are possible.
- **`publish(..., Confirmed.ExactlyOnce)`** (QoS 2): the message is delivered exactly once via a four-part handshake.

## Awaiting delivery

What a call may answer is decided by what you passed in. A client opened without a store answers a closed list of three, and the compiler
checks your `when`:

```kotlin region=publish
val topic = TopicName.of("sensors/7/temp")
when (val result = mqtt.publish(topic, "21.5".toReadBuffer(), Confirmed.AtLeastOnce)) {
    is PublishResult.Acked -> println("the broker has it")
    is PublishResult.SentNoAck -> println("sent, no answer: it may have arrived (${result.why})")
    is PublishResult.Failed -> println("it never left: ${result.why}")
}
```

QoS 0 answers `Qos0PublishResult.Sent` or `Qos0PublishResult.Failed`. A client opened with a store (`connectMqtt(address, connect, store)`)
answers `PublishResult` and the compiler also asks for `QueuedInStore`: the message is in the store and a later run may still send it.

`publishTracked` gives a handle to watch. Its `state` moves `Queued` → `Sending` → `Sent` → `Acked` → `Completed` (QoS 2), `await()`
answers as `publish` does, and `cancel()` answers `Cancellation.Cancelled` when nothing of the message was written, or
`Cancellation.TooLate`. After a restart, `mqtt.outgoing(key).forEach { it.cancel() }` cancels what the store still holds.

Order is promised only per topic and QoS: two messages of the same topic and QoS reach the broker in the order they were sent. Nothing is
promised between topics, or between QoS levels of one topic.

Because the session is kept, an unacknowledged QoS 1 or 2 publish is sent again after a reconnect while the broker keeps the session. See
[Stores](../core-concepts/persistence.md) and [Reconnecting](./reconnection-and-high-availability.md).

## How many at once

`MqttSettings.limits` bounds the publishes and subscribes that wait for an answer (`maxInFlightOps`, at least 3) and the inbound window
(`maxHeldMessages`; on 5.0 at most the Receive Maximum that CONNECT announced). The broker's own Receive Maximum applies too on 5.0.
A small window is reached soon: with a store, a handler that is behind has its oldest messages stored so that it does not stop the other topics.

## QoS on subscribe

`subscribe(filter, qos, atLeast)` asks for a QoS. The broker may grant less, and `granted` says what it did, inside the block
(`MqttSubscription.granted`) and in `SubscribeResult.Acked`. `atLeast` is the lowest grant you accept: below it the answer is
`SubscribeResult.GrantedTooLow`, the filter is unsubscribed again and the block never runs.

## Ending

A graceful end (the scope's, or `close()`) sends DISCONNECT and waits, within `closeWithin`, so that a publish on its way can finish.
An immediate end cuts the link: a publish not yet acknowledged is cut with it and told in the report as `MqttUnfinished`.
