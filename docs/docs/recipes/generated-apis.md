---
title: Generated APIs
---

# Generated APIs

You describe your MQTT messages as a Kotlin interface. The build writes the code that sends and receives them. You never build a
topic string, encode a payload by hand or decode one.

This page is for someone who has not used the library before. Every code block is compiled with the library (`mqtt-ksp-e2e`), and a
test fails when this page and that code differ.

## Add it

The generator is a KSP processor, `mqtt-ksp`. Your messages are ordinary classes marked `@ProtocolMessage` (buffer-codec writes their
codecs). The generated API needs the 5.0 client when it has a request, and the 3.1.1 client otherwise.

## Describe your messages

A topic level that changes is a `@TopicLevel` parameter. Give it a type of its own, such as a value class around a number:

```kotlin region=messages
@JvmInline
value class RoomId(
    val raw: Int,
)

@ProtocolMessage
data class Reading(
    val celsius: Float,
)

@ProtocolMessage
data class Target(
    val celsius: Float,
)

@ProtocolMessage
sealed interface SetTargetReply {
    @PacketType(1)
    @ProtocolMessage
    data object Done : SetTargetReply

    @PacketType(2)
    @ProtocolMessage
    data class TooHot(
        val limit: Float,
    ) : SetTargetReply
}
```

An answer your application gives, such as `TooHot`, is a type of your own inside the message. MQTT has no status for it.

## Describe the API

One function for each thing you do. The annotation says the topic and the QoS; the function's result type says what you get back.

```kotlin region=api
@MqttApi
interface Thermostat {
    // Send: the {room} in the topic is the parameter marked @TopicLevel.
    @Publish("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun report(
        @TopicLevel room: RoomId,
        reading: Reading,
    ): PublishResult.Settled

    // Receive one room.
    @Subscribe("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun <R> readings(
        @TopicLevel room: RoomId,
        block: suspend Incoming<Reading>.() -> R,
    ): SubscribeResult<R>

    // Receive every room, and learn which room each message came from.
    @Subscribe("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun <R> allRooms(block: suspend IncomingFrom<RoomId, Reading>.() -> R): SubscribeResult<R>

    // Ask a question and wait for the answer (MQTT 5.0 only).
    @Request("home/{room}/target", qos = QoS.AtLeastOnce)
    suspend fun setTarget(
        @TopicLevel room: RoomId,
        target: Target,
    ): RequestResult<SetTargetReply>
}
```

| You write | What it does | Result |
|---|---|---|
| `@Publish`, QoS 1 or 2 | sends and waits for the broker's first answer | `PublishResult.Settled`: `Acked`, `SentNoAck`, `Failed` (a client with a store answers `PublishResult`, which has `QueuedInStore` too) |
| `@Publish`, QoS 0 | sends and waits for the write | `Qos0PublishResult`: `Sent` or `Failed` |
| `@Publish` returning `PublishHandle<PublishResult.Settled>` | queues it and gives you a handle to watch (QoS 1 or 2) | `PublishHandle` |
| `@Subscribe` | subscribes for as long as your block runs | `SubscribeResult<R>` |
| `@Request` | publishes a question and waits for its response | `RequestResult<T>` |

The payload is exactly the message. If a codec throws while encoding, you get `Failed` with the reason `EncodingFailed`, not an exception.

## Connect and use it

```kotlin region=connect
suspend fun ConnectionScope.connect(): Mqtt5<PublishResult.Settled> =
    connectMqtt5(
        "mqtt://localhost",
        Mqtt5Connect("thermostat").withKeepAlive(KeepAlive.seconds(30)),
    ).fold({ it }, { error("not opened: $it") })
```

`Thermostat(mqtt)` makes the API. A result is a closed list, so `when` tells you what happened:

```kotlin region=use
suspend fun use(mqtt: Mqtt5<PublishResult.Settled>) {
    val home = Thermostat(mqtt)

    when (val sent = home.report(RoomId(1), Reading(21.5f))) {
        is PublishResult.Acked -> println("the broker has it")
        is PublishResult.SentNoAck -> println("sent, and no answer: ${sent.why}")
        is PublishResult.Failed -> println("not sent: ${sent.why}")
    }

    home.allRooms { println("hot: ${hotRooms(25f)}") }

    when (val answer = home.setTarget(RoomId(1), Target(19f))) {
        is RequestResult.Response ->
            when (val reply = answer.value) {
                SetTargetReply.Done -> println("done")
                is SetTargetReply.TooHot -> println("at most ${reply.limit}")
            }
        else -> println("no answer: $answer")
    }
}
```

## Wildcard levels

`{room}` in a `@Subscribe` that has no `@TopicLevel` parameter is a `+` in the filter. The block then gets an `IncomingFrom<RoomId, Reading>`: each
message arrives with the room read from its own topic. A message whose room is not a `RoomId` (the text `lamp`, say) is counted as unreadable and never
stops the subscription. A level type that is itself a class of several levels (`Place(building, sensor)`) reads two levels at once.

A wildcard in a `@Publish` cannot work, and the build says so.

## Test without a server

Write the handler against `IncomingFrom` (or `Incoming`) and feed it with `incomingFromOf` (or `incomingOf`) from `mqtt-testkit`:

```kotlin region=handler
/** The rooms that read hotter than [limit]: a handler written against IncomingFrom, so a test can feed it without a broker. */
suspend fun IncomingFrom<RoomId, Reading>.hotRooms(limit: Float): List<RoomId> {
    val hot = ArrayList<RoomId>()
    readEach { room, reading -> if (reading.celsius > limit) hot += room }
    return hot
}
```

```kotlin region=test
@Test
fun theHotRoomsAreTheOnesAboveTheLimit() =
    runTest {
        val incoming =
            incomingFromOf(
                RoomId(1) to Reading(21f),
                RoomId(2) to Reading(27f),
                RoomId(3) to Reading(30f),
            )
        assertEquals(listOf(RoomId(2), RoomId(3)), incoming.hotRooms(25f))
    }
```

## What the build refuses

The error is at the line of your function:

```text
a wildcard in a publish:           no level to fill, so nothing to send
{room} has no @TopicLevel:         a publish passes every level
@TopicLevel x matches no {x}:      the topic does not name it
a QoS 0 publish has no handle:     it returns Qos0PublishResult
a QoS 0 request has no handle:     write a suspend function returning Qos0RequestResult
the codec of a message is missing: add @ProtocolMessage, or @UseCodec
a request needs both codecs:       one error for the question, one for the answer
```

An interface with a `@Request` takes `Mqtt5`; any other takes `Mqtt`. A request on a 3.1.1 client is a type error, not a run-time one.
A text level that holds `/`, `+` or `#` cannot be a topic level: sending it answers `Failed` with `InvalidTopicLevel`.
