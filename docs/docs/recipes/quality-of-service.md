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

```kotlin
when (val result = mqtt.publish(topic, payload, Confirmed.AtLeastOnce)) {
    is PublishResult.Acked -> println("the broker has it")
    is PublishResult.SentNoAck -> println("written, and no answer came: ${result.why}") // not a failure; it may have arrived
    is PublishResult.Failed -> println("not sent: ${result.why}") // a broker refusal is Failed(PublishRefused(code))
}
```

QoS 0 answers `Qos0PublishResult.Sent` or `Qos0PublishResult.Failed`. A client opened with a store (`connectMqtt(address, connect, store)`)
answers `PublishResult` and the compiler also asks for `QueuedInStore`: the message is in the store and a later run may still send it.

`publishTracked` gives a handle to watch. Its `state` moves `Queued` → `Sending` → `Sent` → `Acked` → `Completed` (QoS 2), `await()`
answers as `publish` does, and `cancel()` answers `Cancellation.Cancelled` when nothing of the message was written, or
`Cancellation.TooLate`. After a restart, `mqtt.outgoing(key).forEach { it.cancel() }` cancels what the store still holds.

Order is promised only per topic and QoS: two messages of the same topic and QoS reach the broker in the order they were sent. Nothing is
promised between topics, or between QoS levels of one topic.

Because the session is kept, an unacknowledged QoS 1/2 publish is resent after a reconnect or
restart while the broker keeps the session. See [Persistence](../core-concepts/persistence.md) and
[Reconnection & High Availability](./reconnection-and-high-availability.md).

## Send quota

QoS 1/2 `publish` suspends until two things are true: a session exists, and the send quota has room.
The quota is the smaller of the client's `InFlightLimit` and the broker's Receive Maximum from the
CONNACK. It is read again on every connection, so a broker that lowers its Receive Maximum is honored
after a reconnect. MQTT 3.1.1 has no Receive Maximum, so there only `InFlightLimit` applies.

```kotlin
import com.ditchoom.mqtt.client.InFlightLimit

val client =
    MqttClient.start(
        scope = scope,
        broker = broker,
        persistence = persistence,
        endpoint = endpoint,
        inFlightLimit = InFlightLimit(32),
    )
```

The default is `InFlightLimit.ProtocolMaximum` (65,535), so the broker's Receive Maximum usually
decides.

## QoS on subscribe

`subscribe` takes a `maxQos` (default `AT_LEAST_ONCE`): the maximum QoS at which the broker will
deliver matching messages to you. The broker may downgrade delivery to this ceiling.

```kotlin
client.subscribe("t", OpaquePublishPayloadCodec, maxQos = QualityOfService.EXACTLY_ONCE).subAck.await()
```

## Draining on shutdown

To make sure in-flight QoS 1/2 messages finish before you stop, shut down with `drain = true`:

```kotlin
client.shutdown(sendDisconnect = true, drain = true)
```
