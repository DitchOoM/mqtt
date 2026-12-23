---
sidebar_position: 4
---

# Sessions: what the client asks the broker to keep

A session is what the broker keeps for a client id between connections: its subscriptions and the QoS 1 and 2 messages in flight or waiting for it. With no store, the client decides like this (`SessionPolicy.Automatic`), and **a value you choose always wins**.

| | First connect of a client object | Each reconnect of the same object | `close()` | The process is killed |
|---|---|---|---|---|
| MQTT 5.0 | Clean Start = 1, Session Expiry Interval 0xFFFFFFFF (does not expire) | Clean Start = 0, same expiry | DISCONNECT with Session Expiry Interval 0: the broker forgets | the broker keeps the session until its own limit removes it |
| MQTT 3.1.1 | Clean Session = 0. If the CONNACK says Session Present, an earlier process left it: DISCONNECT, then one clean connect wipes it, then Clean Session = 0 again. Nothing of the old session is read or acknowledged before the wipe | Clean Session = 0 | DISCONNECT, then one short extra connection: Clean Session = 1, DISCONNECT. It runs inside `closeWithin` and never makes `close()` fail | the broker keeps the session until its own limit removes it |

A lower Session Expiry Interval in the CONNACK wins, and `Mqtt5.connection` shows the one in force (`MqttConnection.Connected5.expiry`). A new process is a new client object, so it starts clean ([MQTT-3.2.2-4]).

## What it costs on 3.1.1

3.1.1 has only the Clean Session flag and no expiry, so the same promises cost more there: extra connections at the first connect, only when an earlier process left a session behind, and one extra connection at `close()`. The wipe is part of that one connect: it waits for no backoff, uses no attempt of the reconnect plan and works with `Reconnect.Never`. These clean connections carry no Will. A 3.1.1 broker never drops a Clean Session = 0 session by itself unless its own setting says so.

A 3.1.1 client with an **empty client id** is always clean: the protocol does not let a nameless client keep a session ([MQTT-3.1.3-7]).

## A random client id leaves a session behind

A random client id names a session nobody will resume. If the process ends without `close()`, the broker keeps that session (and queues QoS 1 and 2 messages for it) until its own limit removes it. Use a fixed client id for a client that must pick up where it was, and call `close()` when it is done.

## Two clients with one client id

A client id names one session, and a broker lets only one connection hold it. When a second client connects with the same id, the broker closes the first one's link. The first client then reconnects by its plan and takes the session back, and the two go on taking it from each other.

- On 5.0 the reason is shown: `Mqtt.state` is `Waiting` with `End.PeerClosed(SessionTakenOver)`.
- 3.1.1 has no reason to show: the link is `End.Lost`, as after any outage. Links that are lost again and again right after they came up are the sign.
- The session is shared while this lasts. A message goes to whichever client is connected, a clean first connect of one drops what the broker held for the other, and `close()` of one makes the broker forget the session of both.

Give every running instance its own client id.

## Choosing yourself

- `withSessionPolicy(SessionPolicy.AlwaysClean)` sends Clean on every CONNECT.
- `withSessionPolicy(SessionPolicy.AlwaysResume)` (3.1.1 only) sends Clean Session = 0 on every CONNECT and takes over the session an earlier process left, with the messages the broker queued for it. Clients that keep no state of their own work this way. A message that arrives before you subscribed goes to `MqttSettings.unmatched`. What the client lost of the session (no store, or a store that was emptied) is not wiped at the broker: the broker may still hold the packet identifier of an unfinished QoS 2 publish, and until PUBREL it takes a new PUBLISH under that identifier for a repetition and drops it. So when the broker says Session Present, the client first sends PUBREL for every identifier it can use (as many as its `maxInFlightOps` rounded up to a power of two; 1 024 by default, 4 bytes each) before the first QoS 2 PUBLISH (QoS 0 and 1, and acknowledgements, are not held; what is queued behind that QoS 2 publish waits for it, so the queue keeps its order) and writes no QoS 2 PUBLISH before every PUBCOMP is in: one round trip, once per session. A message the broker still held for such an identifier is then released, and the queued messages and subscriptions stay. A broker that closes the link or answers nothing (`connAckWithin`) is asked once more; after the second time the QoS 2 publishes that waited end as `IdentifiersNotReleased` (never sent) and the observer is told `MqttReleaseNotAnswered`. The session is never wiped for this. A broker without QoS 2 support (check the limits of managed brokers) may close on PUBREL: use QoS 0 or 1 there. A message the broker sends again that the client has no record of is a new message (a PUBLISH) or answered with PUBCOMP and not delivered (a PUBREL), so the application may see a message twice when its record was lost between handling and the broker's PUBREC.
- 5.0 does not offer `AlwaysResume` without a store: a client that has no session state must close the connection when the broker still has a session ([MQTT-3.2.2-4]).
- On 5.0, a Session Expiry Interval you set in the CONNECT properties is sent as you set it, and `close()` leaves the session as it is.
- `withSessionPolicy(SessionPolicy.Automatic)` goes back to the default.

## Seeing what the broker kept

`Mqtt.connection` is `NotConnected` or `Connected` with `session` = `BrokerSession.Kept` or `BrokerSession.Fresh` (Session Present). A subscription never reports missed messages: it delivers what arrives.

When a client is over, however it ended, the observer in `MqttSettings` gets one `MqttSessionLeft` if the broker could hold a session of it:

- `Forgotten`: the broker was made to drop it.
- `MayRemain(why)`: it may still be there, because you asked for it (`KeptAsAsked`), no link was up to say it on (`NoLink`), the close's limit was over first (`NotInTime`), the owner cut the client (`Cut`), or the last link or the clean connection failed (`Failed`).

## Every case

What you ask, what the broker answers to the first CONNECT, and where the link breaks or how the client ends. This is the table the client's tests play.

| You ask | The broker answers | Then | `Mqtt.connection` | The client | `MqttSessionLeft` |
|---|---|---|---|---|---|
| 3.1.1 default<br/>3.1.1 `AlwaysResume`<br/>3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 default<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean`<br/>5.0 `AlwaysClean` with your own expiry | refuses | ends by itself | never connected | closed: `ConnectRefused` | not told |
| 3.1.1 default | Session Present 1 | `close()` while up | `Fresh`, after the wipe | closed | `Forgotten` |
| 3.1.1 default | Session Present 1 | `close()` before the wipe is done | never connected | closed | `Forgotten` |
| 3.1.1 `AlwaysResume` | Session Present 1 | `close()` while up | `Kept` | closed | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean`<br/>5.0 default | Session Present 1 | `close()` while up | never connected | closed: `SessionPresentAfterCleanStart` | `MayRemain(Failed(SessionPresentAfterCleanStart))` |
| 5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | Session Present 1 | `close()` while up | never connected | closed: `SessionPresentAfterCleanStart` | `MayRemain(KeptAsAsked)` |
| 3.1.1 default<br/>5.0 default | Session Present 0 | `close()` while up | `Fresh` | closed | `Forgotten` |
| 3.1.1 default | Session Present 0 | `close()` while up; the clean connection is refused | `Fresh` | closed | `MayRemain(Failed(ConnectRefused))` |
| 3.1.1 default | Session Present 0 | `close()` while up; the clean connection breaks | `Fresh` | closed | `MayRemain(Failed(Lost))` |
| 3.1.1 default | Session Present 0 | `close()` while up; the clean connection cannot be dialled | `Fresh` | closed | `MayRemain(Failed(the dial's failure))` |
| 3.1.1 default | Session Present 0 | `close()` while up; the clean connection gets no CONNACK in time | `Fresh` | closed | `MayRemain(NotInTime)` |
| 3.1.1 default<br/>5.0 default | Session Present 0 | the link breaks, then `close()` | `Fresh` | closed | `MayRemain(NoLink)` |
| 3.1.1 default<br/>5.0 default | Session Present 0 | the link breaks and the reconnect plan gives up | `Fresh` | closed: `Lost` | `MayRemain(Failed(Lost))` |
| 3.1.1 default<br/>5.0 default | Session Present 0 | an immediate end of the owner | `Fresh` | cut | `MayRemain(Cut)` |
| 3.1.1 default<br/>5.0 default | nothing | the link breaks, then `close()` | never connected | closed | `MayRemain(NoLink)` |
| 3.1.1 default<br/>5.0 default | nothing | the link breaks and the reconnect plan gives up | never connected | closed: `Lost` | `MayRemain(Failed(Lost))` |
| 3.1.1 default<br/>5.0 default | nothing | an immediate end of the owner | never connected | cut | `MayRemain(Cut)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | Session Present 0 | `close()` while up or the link breaks, then `close()` | `Fresh` | closed | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | Session Present 0 | the link breaks and the reconnect plan gives up | `Fresh` | closed: `Lost` | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | Session Present 0 | an immediate end of the owner | `Fresh` | cut | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | nothing | the link breaks, then `close()` | never connected | closed | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | nothing | the link breaks and the reconnect plan gives up | never connected | closed: `Lost` | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysResume`<br/>5.0 default with your own expiry<br/>5.0 `AlwaysClean` with your own expiry | nothing | an immediate end of the owner | never connected | cut | `MayRemain(KeptAsAsked)` |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | Session Present 0 | `close()` while up or the link breaks, then `close()` | `Fresh` | closed | not told |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | Session Present 0 | the link breaks and the reconnect plan gives up | `Fresh` | closed: `Lost` | not told |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | Session Present 0 | an immediate end of the owner | `Fresh` | cut | not told |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | nothing | the link breaks, then `close()` | never connected | closed | not told |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | nothing | the link breaks and the reconnect plan gives up | never connected | closed: `Lost` | not told |
| 3.1.1 `AlwaysClean`<br/>3.1.1 with an empty client id<br/>5.0 `AlwaysClean` | nothing | an immediate end of the owner | never connected | cut | not told |

`Fresh` and `Kept` are what `Mqtt.connection` showed. With `not told` the broker held nothing, so there was nothing to tell.
