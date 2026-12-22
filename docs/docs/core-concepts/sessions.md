---
sidebar_position: 4
---

# Sessions: what the client asks the broker to keep

A session is what the broker keeps for a client id between connections: its subscriptions and the QoS 1 and 2 messages in flight or waiting for it. With no store, the client decides like this, and **a value you choose always wins**.

| | First connect of a client object | Each reconnect of the same object | `close()` | The process is killed |
|---|---|---|---|---|
| MQTT 5.0 | Clean Start = 1, Session Expiry Interval 0xFFFFFFFF (does not expire) | Clean Start = 0, same expiry | DISCONNECT with Session Expiry Interval 0: the broker forgets | the broker keeps the session until its own limit removes it |
| MQTT 3.1.1 | Clean Session = 0. If the CONNACK says Session Present, an earlier process left it: DISCONNECT, then one clean connect wipes it, then Clean Session = 0 again. Nothing of the old session is read or acknowledged before the wipe | Clean Session = 0 | DISCONNECT, then one short extra connection: Clean Session = 1, DISCONNECT. It runs inside `closeWithin`, never makes `close()` fail, and is skipped when the link was already gone. The observer gets a `MqttSessionForgotten` that says whether the broker was told | the broker keeps the session until its own limit removes it |

A lower Session Expiry Interval in the CONNACK wins, and `Mqtt.connection` shows the one in force (`MqttConnection.Connected5.expiry`). A new process is a new client object, so it starts clean ([MQTT-3.2.2-4]).

## What it costs on 3.1.1

3.1.1 has only the Clean Session flag and no expiry, so the same promises cost more there: one extra connection at the first connect, only when an earlier process left a session behind, and one extra connection at `close()`. A 3.1.1 broker never drops a Clean Session = 0 session by itself unless its own setting says so.

## A random client id leaves a session behind

A random client id names a session nobody will resume. If the process ends without `close()`, the broker keeps that session (and queues QoS 1 and 2 messages for it) until its own limit removes it. Use a fixed client id for a client that must pick up where it was, and call `close()` when it is done.

## Choosing yourself

`withSessionStart(SessionStart.Clean)` sends Clean on every CONNECT; `withSessionStart(SessionStart.Resume)` sends Resume on every CONNECT. Either turns all of the above off, on both versions. On 5.0, a Session Expiry Interval you set in the CONNECT properties is sent as you set it, and `close()` leaves the session as it is.

## Seeing what the broker kept

`Mqtt.connection` is `NotConnected` or `Connected` with `session` = `BrokerSession.Kept` or `BrokerSession.Fresh` (Session Present). A subscription never reports missed messages: it delivers what arrives.
