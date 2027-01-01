---
title: Typed Payloads
---

# Typed Payloads

A payload is a buffer. To work with your own types, give the publish an `Encoder<T>` of buffer and read with a decoder. The library
does not copy the payload into a `ByteArray` on either side.

## Publish a value

The client encodes the value with the encoder straight into the memory of the message. A value with an exact `WireSize` is allocated
once; otherwise the message starts at its likely size and doubles until the value fits, up to the server's Maximum Packet Size. An encoder that
throws is `Failed(EncodingFailed)` and nothing is sent.

```kotlin region=typedPublish
val celsius =
    object : Encoder<Double> {
        override fun encode(
            buffer: WriteBuffer,
            value: Double,
            context: EncodeContext,
        ) {
            buffer.writeText(value.toString(), Charset.UTF8)
        }
    }
val result = mqtt.publish(TopicName.of("sensors/7/temp"), 21.5, celsius, Confirmed.AtLeastOnce)
```

`publishAtMostOnce` and `publishTracked` have the same form.

## Read values

`readEach` with a decoder runs for every message until the subscription ends. A message that does not decode does not end the
subscription: it goes to `unreadable` (or is counted in `MqttSubscription.unreadable`) and is acknowledged, so the broker does not send it again.

```kotlin region=typedRead
mqtt.subscribe(TopicFilter.of("sensors/+/temp"), QoS.AtLeastOnce) {
    readEach(
        decode = { payload -> payload.readText(payload.remaining(), Charset.UTF8).toDouble() },
        unreadable = { println("not a number: ${it.why}") },
    ) { celsius ->
        println("$celsius degrees")
    }
}
```

## Generated

Codecs of messages marked `@ProtocolMessage` are written by buffer's processor. A whole API (topics, QoS, payload types) can be generated
from an interface: see [Generated APIs](./generated-apis.md).
