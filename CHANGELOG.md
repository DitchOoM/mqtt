# Changelog

All notable changes to this project are documented here. The format is based on
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Publishing: alphas
- `com.ditchoom:mqtt-*` goes out as `4.0.0-alpha01` (the next major after the stable 3.0.0) with the workflow "Publish alpha" (`alpha.yaml`): a dry run builds and validates once, and the publish run promotes exactly those bytes. Every `.module` of an alpha says `org.gradle.status: milestone`, so no build takes it as `latest.release`. A stable release is refused while a dependency is a prerelease.

### Migration: socket 5.0.0-alpha21 (buffer 7.0.0-alpha16)
- Moves to socket 5.0.0-alpha21: TLS is written out (`ClientTls.Plaintext`), `Outcome<T, F>` names its failure type, `ConnectionScope` is `com.ditchoom:transport`. See the table in `docs/docs/migration.md`.
- **Publish results by what is passed in:** `Mqtt<R>` and `MqttStore<R>`. Without a store `PublishResult.Settled` (`Acked`, `SentNoAck`, `Failed`); with one `PublishResult` also has `QueuedInStore`. `NotSent` and `Refused` are `Failed` (a refusal is `Failed(PublishRefused)`), `StillStored` is `QueuedInStore`, QoS 0 answers `Sent` or `Failed`. A handle's `Written` is `Sent`, `takeBack()` is `cancel()` answering `Cancelled` or `TooLate`. Order is promised per topic and QoS only.
- **Addresses:** `connectMqtt("mqtt://host")` and `mqtts://`; a login in the address is refused (`BadMqttAddress.LoginInAddress`). `connectMqtt` answers `MqttNotOpened`.

### Migration: socket 5.0.0-alpha19 (from Maven Central)
- Moves to socket 5.0.0-alpha19 (buffer stays 7.0.0-alpha14). Nothing of this library changes for an app. A test that scripts a network finds `ScriptedNetworkMonitor` and `networkMonitorScript` in `com.ditchoom.testkit` now.
- This library uses no internal marker of socket any more: the public API, `Experimental…Api` and `EngineApi` are enough. `checkNoSocketInternals` (part of `check`, and of the Linux lane) fails when production code or a build script opts in to one.
- **A store has a calendar of its own:** `MqttStore.inMemory(broker, calendar = …)`, and the same last argument on `MqttStore.Kept` for a store engine. It says when a message was stored, which a Message Expiry Interval counts from. The default is the system's, as before; the wall clock of the `TransportConfig` is not read any more. Compiled callers need a rebuild.

### Migration: socket 5.0.0-alpha18 (from Maven Central)
- Moves to socket 5.0.0-alpha18 (buffer stays 7.0.0-alpha14). Nothing of this library changes for an app: it uses none of the names that moved (`StandbyLink` is now `com.ditchoom.network.StandbyLink`, `LinkPaths` keeps only `reopen()`), and its tests passed unchanged.
- No module searches `mavenLocal()` any more unless a snapshot is asked for (`-PditchoomSocketVersion=` and its siblings) or CI built an upstream library from source: socket, buffer and websocket come from Maven Central on a developer's machine too. The `.github/upstream-refs` lines of earlier alphas are gone.
- Test: the kind of a CONNACK refusal decides whether the session dials again, for both versions (a refusal that may pass is dialled again after a backoff; bad credentials and a banned client are not).

### Migration: socket 5.0.0-alpha17 and buffer 7.0.0-alpha14 (from Maven Central)
- **Every failure of this library has a `kind`.** `MqttRejected` and `MqttUnavailable` are gone: `MqttFailure` is the one sealed root of `mqtt-machine` (`MqttCoreFailure` of `mqtt-core`, for `InvalidTopic`), and `failure.kind` answers the eleven words of `FailureKind`. Code that matched `is MqttRejected` / `is MqttUnavailable` asks `kind` (`kind.retry` says whether the same call may work). The text of `toString()` lost its branch: `Failure/Mqtt/ConnectRefused(...)`, not `Failure/Rejected/Mqtt/ConnectRefused(...)`.

  | Failure | Kind |
  |---|---|
  | `InvalidTopic`, `InvalidTopicLevel`, `NoReplyTopic`, `EncodingFailed`, `FilterHeldWithOtherOptions`, `QosAboveServerMaximum`, `PacketAboveServerMaximum`, `EncodingAboveServerMaximum`, `TopicAliasAboveServerMaximum` | `WrongCall` |
  | `RetainNotAvailable`, `WildcardsNotAvailable`, `SharedSubscriptionsNotAvailable`, `SessionDiscarded`, `MessageExpired` | `Declined` |
  | `ConnectRefused`, `ConnectRefusedForNow`, `SubscribeRefused`, `ReplyTopicRefused` | the kind of the code: 0x86, 0x87, 0x8C `Declined.LoginNeeded`; 0x88, 0x8B `NoConnection`; 0x89, 0x96, 0x97, 0x9F `Busy`; 0x81, 0x82, 0x91 to 0x94 `PeerBroken`; every other code `Declined` (a banned client does not dial for ever). 3.1.1: 1 and 2 `Declined`, 3 `NoConnection`, 4 and 5 `LoginNeeded` |
  | `PublishNotResent` | the kind of `because` |
  | `PublishQueueFull`, `SessionOverfull`, `StoreIsFull` | `Busy` |
  | `OfflineNow`, `IdentifiersNotReleased` | `NoConnection` |
  | `PublishTakenBack`, `SessionEnded` | `Stopped` |
  | `UndecodablePayload` | `PeerBroken` |
  | `NotAcked` | the kind of the result's cause; `Declined` for a publish that may have arrived (`SentNoAck`) or that the store still holds: sending it again duplicates it, so ask the result first |
  | `MqttStoreRefused`, `StoreIsStopped` | `Busy` (in use), `Declined` (a newer format, the other version), `WrongCall` (no client id, session not kept, over limits), `Unexpected` (damaged, storage failed), `Stopped` (closed) |

  The table is read from the code of a refusal only (CONNACK, SUBACK, PUBACK). The kind of a server's DISCONNECT (`End.PeerClosed(code)`) is still the code's own, `NoConnection`, which asks for a new link as before; a `Declined` there would end the session (a session taken over by a second client with the same id is one such: it still dials again).
- **A peer's FIN ends the link.** A broker that closed its side with no DISCONNECT left the client `Live` on a half-closed connection for ever; now the client finishes its own stream, the link ends as a lost link, and the session dials again.
- **`MqttSubscription` no longer extends `ReceiveStream`** (gone in socket alpha17): it declares `readEach`, `read` and `state` itself, with the same signatures.
- **`EngineApi`** (`com.ditchoom.sansio`) replaces `InternalIoApi` and `InternalSocketApi` for what a protocol builds on.
- **iosX64 is no longer built** (socket publishes no iosX64 artifact); `watchosDeviceArm64` stays.
- Tests: one set of client tests (connect, QoS 0/1/2, subscribe, a kept session, the server closing the link, a lost link) runs over TCP on the test kit's network and on the operating system's sockets; the carrier is the only parameter, so a WebSocket, QUIC or WebTransport stream can run the same set.

### Migration: results replace `CallResult` and the failure wrappers (owner decisions 2026-12-20/22)
Every call answers a closed list of cases that never throws. One line per type that went:

| Was (deleted) | Now |
|---|---|
| `Mqtt.publish(topic, payload, qos: QoS): CallResult<Published>` | `publish(topic, payload, qos: Confirmed, retain): PublishResult` (`Acked` / `Refused` / `NotSent` / `SentNoAck`) for QoS 1 and 2; `publishAtMostOnce(topic, payload, retain): Qos0PublishResult` (`Sent` / `NotSent`) for QoS 0 |
| `Published` (milestone, reason) and its `reason5` view | `PublishResult.Acked.reason: AckReason` (`NoCode` on 3.1.1, `AckReason.Given(code)` on 5.0); typed view `AckReason.Given.reason5` |
| `Milestone`, `MilestoneOutOfReach` and the `until` parameter of `publish` | gone: `publish` waits for the broker's first answer (QoS 2: PUBREC), `publishAtMostOnce` for the write; to see more, take `publishTracked` |
| `PublishNotSent(why)`, `PublishSentNoAck(why)` (failure wrappers) | `PublishResult.NotSent(why)`, `PublishResult.SentNoAck(why)` |
| `PublishRefused(code)` and `PublishRefused.reason5` | `PublishResult.Refused(code)` and `PublishResult.Refused.reason5` |
| `PublishState.Queued/Sending/Written/Acked/Received/Completed/Failed` | `PublishState.Open.{Queued, Sending, Written, Acked(reason)}` and `PublishState.Ended.{Acked, Completed, Failed, NotCompleted}`: open and ended are different types. QoS 2 is `Open.Acked` at PUBREC (was `Received`) and `Ended.Completed` at PUBCOMP |
| `PublishHandle` with `state` only | adds `await(): PublishResult` and `awaitCompletion(): PublishCompletion` (`Completed` / `NotCompleted(why)`) |
| `publishTracked(..., qos: QoS)` accepted QoS 0 | takes `Confirmed` (QoS 1 or 2): a QoS 0 publish has no handle, nobody confirms it |
| `OutgoingState.Open(state: PublishState)` | `OutgoingState.Open(state: PublishState.Open)`: an end cannot be held |
| `OutgoingPublish.view(gone, block)` could run both blocks | runs exactly one |
| `subscribe(filter, qos)` and `subscribe(request)` without a block, answering `CallResult<MqttSubscription>` (you called `unsubscribe()` yourself) | `subscribe(filter, qos, atLeast) { ... }`: the block has the subscription, leaving it unsubscribes, and the call answers `SubscribeResult` (`Acked(granted, value)` / `Refused` / `GrantedTooLow` / `NotSubscribed`). To keep a subscription as long as a screen or a service lives, run the call in that scope |
| the fact `MqttSessionForgotten`, told only when the broker was made to forget | the fact `MqttSessionLeft(outcome)`, told however the client ended: `ForgetOutcome.Forgotten` or `MayRemain(why)`; `Level.Warning` when a session may be left behind unasked |

### Added: generated MQTT APIs (`mqtt-ksp`, on `api-ksp`)
Describe your messages as an interface and the build writes the calls; see the guide "Generated APIs" (every block of it is compiled).
- `@MqttApi`, `@Publish(topic, qos)`, `@Subscribe(topic, qos)`, `@Request(topic, qos)` and `@TopicLevel` (a method parameter that fills a `{level}` of the topic). `SensorApi(mqtt)` makes the API; the payload is exactly the message.
- Results as the types say: `PublishResult` / `Qos0PublishResult` / `PublishHandle`, `SubscribeResult<R>`, `RequestResult<T>` / `Qos0RequestResult<T>` / `RequestHandle<T>`. An application's own error is a type of its own inside the message, never a status MQTT does not have.
- `IncomingFrom<Levels, Message>`: `readEach { levels, message -> }`, the levels read from the received topic's bytes in place (nothing is allocated for a message). A message whose levels or payload do not read is `Unreadable` and never ends the subscription.
- Build errors at the source line: a wildcard in a publish, a `{level}` with no `@TopicLevel`, a `@TopicLevel` the topic does not name, a level type that is not a number, an enum or text, a missing codec (for a request: the question's and the answer's), the result type that does not match the QoS, a QoS 0 publish or request with a handle.
- An interface with an `@Request` takes `Mqtt5`; any other takes `Mqtt`. A request on 3.1.1 is refused by the compiler.
- `mqtt-testkit`: `incomingFromOf(...)` feeds a handler of `IncomingFrom` without a broker, as `incomingOf` does for `Incoming`.
- `Mqtt.publish(topic, value, codec, qos)`, `publishAtMostOnce(topic, value, codec)`, `publishTracked(topic, value, codec, qos)` and `Mqtt5.request` / `requestAtMostOnce` / `requestTracked(topic, question, codec, ...)`: the client encodes into its own memory, so a value is written once and nothing is copied. The size is grown (doubling, from the same memory factory) while a codec runs out of room, up to the server's Maximum Packet Size. A value that cannot fit answers `NotSent(EncodingAboveServerMaximum(maximum, payloadRoom))` and nothing is queued; a codec that throws answers `NotSent(EncodingFailed(cause))`; memory goes back in both cases. A generated publish costs what `mqtt.publishAtMostOnce(topic, value, codec)` costs (allocation gate).
- `PublishHandle.notSent(why)` and `RequestHandle.notSent(why)`: a handle that ended when it was made.
- `InvalidTopicLevel(level)`: a text level holding `/`, `+` or `#` is `NotSent`, checked when sending.
- The opt-ins `MqttGeneratedApi` (what only generated code calls) and, in `mqtt-core`, `MqttCodecInternals` now also cover `LentTopicName.levelCount`, `levelAt` and `TopicLevelText`.

### Added: a client keeps its session in a store
- `connectMqtt(..., store = MqttStore.inMemory(broker))` and `connectMqtt5`: the next client with the same store, broker and client id goes on where
  this one stopped: its unfinished QoS 1/2 publishes, its subscriptions, the messages nobody could handle yet. `MqttStore.None` is the default.
  Engines for files, IndexedDB and SQLite come as modules of their own and plug in as `MqttStore.Kept(broker, factory)`.
- With a store `close()` means "away": the broker keeps the session and queues for it, as long as the subscription's block still ran.
- A store that cannot be opened is refused as `MqttStoreRefused(why)`: `InUse`, `Damaged`, `NewerFormat`, `StorageFailed`, `OtherVersion`,
  `NoClientId`, `SessionNotKept` (a store with `AlwaysClean` or a Session Expiry Interval of 0), `OverLimits(needed, allowed)`. Nothing is
  dialled. There is no fallback: to go on without the session, connect again without a store.
- `MqttStore.Kept.discardSession(clientId)` gives up a session that is refused, without reading it: `Discarded`, `InUse` or `StorageFailed(why)`.
  Only the application does that. `MqttStore.inMemory` answers a `Kept`.
- `Mqtt.endSession()` leaves for good: the store forgets the session in one record, then the broker is told. If the store could not, no
  publish ends as `SessionEnded`: the next run sends them.
- 3.1.1 with `AlwaysResume` and nothing held (a store that has nothing for the client id, or no store): the broker's session is taken over, not wiped, so what it queued and its subscriptions stay. Before the first QoS 2 PUBLISH of such a session, PUBREL for every identifier the client can use goes out and no QoS 2 PUBLISH follows until each PUBCOMP is in (one round trip, once; QoS 0 and 1 are not held, and the order of the queue is kept behind the first QoS 2 one), because the broker may hold such an identifier from an unfinished QoS 2 message and would drop a new one under it. A broker that closes the link or answers nothing on two links in a row does not get the session wiped: the QoS 2 publishes that waited end as `IdentifiersNotReleased` (never sent), and the observer is told `MqttReleaseNotAnswered`; `MqttIdentifiersReleased` is told when the release is answered.
- A received message goes to its handler first and is acknowledged after it. It is stored only when nobody has subscribed yet in this run, or when
  more than three quarters of the window are unacknowledged. QoS 1 writes nothing otherwise; QoS 2 writes its packet identifier.
- `close()` with a store hands over no further message and gives the handlers at work half of `closeWithin` before DISCONNECT, so that a later run
  does not repeat what they handled. A QoS 2 message is handled twice only when the process ends, or the limit passes, while its handler runs.
- Questions (`Mqtt5.request`) are not kept. A 5.0 client with a store accepts no Topic Aliases.
- `Mqtt.kept`: what the store keeps, readable at any time. `subscriptions()` says for each its filter, whether this run reads it, and what waits
  for it (messages, bytes, age of the oldest); `fill` is the store against its bounds; `onChange` is called when something changed.
- `Mqtt.kept.drop(filter)` ends a subscription that no run reads any more: UNSUBSCRIBE is sent (offline: owed, also across a restart), its record
  and the unread messages only it is for are deleted. It answers with how many; several callers may drop one filter at once and hear the same. A broker that
  refuses UNSUBSCRIBE is asked again by the next run. The client never drops one on its own.
- `Mqtt.kept.unclaimed` are the messages no kept subscription is for any more, and `deleteUnclaimed()` deletes exactly those.
- `MqttStoreNearlyFull(fill, most)` warns before a store is full, at three quarters of either bound (`warnAt = WarnAt.ThreeQuarters`), and names who
  holds the most, as `MqttStoreFull` does: a subscription (`MostUnread.Filter`) or messages without one (`MostUnread.Unclaimed`, with the oldest
  topic). From then on no message that has to be stored is acknowledged, on any topic. A full store still takes subscriptions, so subscribing
  and reading empties it.
- Store facts also reach what the transport's config observes (a flight recorder), and say all they hold when they are written.
- `StoreIsFull(limit)` and `StoreIsStopped(why)`: why a publish or a subscribe was not taken.
- Facts for the observer: `MqttMessagesUnread`, `MqttSessionLost`, `MqttStoredPublishFailed`, `MqttStoreFull`, `MqttStoreStopped`, `MqttStoreRepaired`.

### Added: `MessageKey`, a publish the application finds again
- `publish(..., key = MessageKey.of(OrderKey(7, 4711), OrderKeyCodec))` or `MessageKey("text")`; `outgoing(key)` finds it, also after a restart, and
  `takeBack()` takes it back while it cannot have left. At most 256 bytes, equal by its bytes, never sent, stored unencrypted: no secrets.
- `outgoing()`, `outgoingCount` and `outgoingBytes` include what an earlier run left (`Origin.BeforeRestart`).

### Fixed (QoS 2)
- A message queued behind a busy handler when its link was lost was acknowledged and never handled. With or without a store.
- PUBRELs leave in the order of the PUBRECs ([MQTT-4.6.0-4]); they left by identifier.
- Acknowledgements were lost and others sent twice when the server read nothing while more than a window of messages was handled.
- After a failed PUBREC (0x80) the identifier names a new message, also with DUP ([MQTT-4.3.3-9]).

### Added: request and response (MQTT 5.0 §4.10, on `Mqtt5` only)
- `request(topic, payload, qos, decode)`, `requestAtMostOnce(...)` and `requestTracked(...)` publish a question and answer with its response. The first
  one subscribes to the client's one reply topic (`clients/<client id>/replies`, or below the server's Response Information, or
  `Mqtt5Connect.withReplyTopic`); Correlation Data is the client's own. No timeout: use `withTimeout`, or a handle.
- `requestOf(message)` is the answering side: `ReceivedRequest.Answerable.respond(...)`, once.
- `MqttMessage.properties5`: the properties a received message was published with, lent, and `copied()`.

### Changed (queued messages while no link is up)
- **Everything happens when it happens, not when the next link comes.** A message taken back while offline frees its place at once (before, only its
  bytes). A message whose Message Expiry Interval ends while it waits is `NotSent(MessageExpired)` at that time, offline or behind a full window.
- **Written, not acknowledged, and then offline:** when its interval ends the caller is told `SentNoAck(MessageExpired)`. The session still sends the
  packet again when the broker kept the session ([MQTT-4.4.0-1]).
- **A packet sent again carries what is left of its interval** (§3.3.2.3.3), 0 when it is over. Before, it carried the value of its first write.

### Fixed (our last word reaches the server)
- Every DISCONNECT we write is followed by an orderly end, and the server closes the link ([MQTT-3.14.4-1]); one that does not is cut at `closeWithin`.
  Before, the link was reset right behind it, which could overtake it: on 3.1.1 the server then published the client's Will while a stale session
  was wiped ([MQTT-3.1.2-8]), and on 5.0 the reason of a violation was lost (§4.13).
- After a server broke a rule, a 3.1.1 link closes without DISCONNECT, so the Will is published ([MQTT-4.8.0-1], [MQTT-3.1.2-10]).

### Changed (the publish queue, owner decisions 2026-12-21)
- **QoS 0 offline fails at once.** A QoS 0 publish while no link is Live (before the first CONNACK, while CONNECT is out and not answered,
  between links, while the link is being replaced or is ending) answers `PublishNotSent(OfflineNow)` and is never queued. Before, it was
  queued and written when the next link came. A QoS 0 publish placed while a link was Live whose link went before the session took it in is
  settled the same way, never queued for the next link.
- **The queue owns its bytes.** The payload of a publish is copied once into the client's own memory (the transport's buffer factory, one
  buffer kept per pooled publish, 0 B per publish in steady state) when the publish is placed: a caller that returns, is cancelled, or reuses
  or frees its buffer cannot change what is sent. This was a use-after-free: a cancelled QoS 1/2 publish was sent later from its caller's
  buffer. An internal `publishWriting(topic, ...) { write into the queue's memory }` path writes the payload once, with no copy (for the
  generated API).
- **QoS 1/2 offline are queued and sent when online again**, also when their caller's scope was cancelled meanwhile (cancelling stops the wait,
  not the message).
- **A failed publish says whether it left.** `PublishNotSent(why)`: nothing of it was written, safe to send again. `PublishSentNoAck(why)`:
  written to a link that is gone, it may have arrived (`why` is `SessionDiscarded`, `PublishNotResent`, or how the session ended). Before,
  `SessionDiscarded` stood for both. Refusals that cannot succeed as sent (`QosAboveServerMaximum`, `PacketAboveServerMaximum`, ...) are unchanged.
- **The queue is limited by messages and by bytes, full is a typed refusal at once.** Bytes: `Limits.maxQueuedSendBytes` (default 16 MiB),
  counting every message not yet acknowledged; messages: while no link is up, the callers' places (`Limits.maxInFlightOps` minus 2);
  `PublishNotSent(PublishQueueFull(limit, allowed, held, asked))`. While a link is up a full session still makes the caller wait for a place.
- **Take a queued message back**: `PublishHandle.takeBack()` answers `Retraction.TakenBack` while nothing of the message was written (it fails as
  `PublishNotSent(PublishTakenBack)`, its bytes are free at once, its place when the session reaches it) or `Retraction.TooLate`. One
  compare-and-set against the writer decides; a handle of an earlier message cannot take back the next one that reuses the op.
- **MQTT 5 Message Expiry Interval on a waiting message**: one that waited past its interval is dropped when the session reaches it and
  reported `PublishNotSent(MessageExpired)`; one that waited less is written with what is left, rounded up to whole seconds (§3.3.2.3.3).
- **`MqttSubscription.granted`**: the QoS the server granted (SUBACK). A server that takes a filter at a lower QoS than asked was silent; now
  every reader of the filter sees the lower value, and it changes if a fresh session grants differently.

### Fixed (the client obeys the server's CONNACK limits, MQTT 5.0 §3.2.2.3)
A call above a limit the server announced is refused with a typed failure and nothing is written for it; a QoS is never lowered nor a retain flag dropped.
Before, `maximumQoS`, Retain Available, Maximum Packet Size, Topic Alias Maximum and the Wildcard and Shared Subscription Available flags were decoded and
then ignored, so a QoS 2 PUBLISH went to a server that said Maximum QoS 1 (MQTT-3.2.2-11) and was disconnected.

| The server said | A call over it fails with | Rejected |
|---|---|---|
| Maximum QoS (MQTT-3.2.2-11) | `QosAboveServerMaximum(requested, maximum)` | yes |
| Retain Available 0 (MQTT-3.2.2-14) | `RetainNotAvailable` | yes |
| Maximum Packet Size (MQTT-3.2.2-15; PUBLISH, SUBSCRIBE, UNSUBSCRIBE) | `PacketAboveServerMaximum(size, maximum)` | yes |
| Topic Alias Maximum (MQTT-3.2.2-17, -18) | `TopicAliasAboveServerMaximum(alias, maximum)` | yes |
| Wildcard Subscription Available 0 | `WildcardsNotAvailable` | yes |
| Shared Subscription Available 0 | `SharedSubscriptionsNotAvailable` | yes |

When the check happens: a call made while a link is up is checked at the call (so even `until = Queued` answers the failure); a call queued
while offline, and every call in flight across a reconnect, is checked against the limits of the link it is about to be written on, because limits
can differ after a reconnect (the limits of an ended link are forgotten, never applied to the next). A QoS 1/2 PUBLISH written on an earlier link
whose resend the new link's server forbids (the session was kept, §4.4, and its Maximum QoS dropped) is not sent: it fails with
`PublishNotResent(because)`, an `MqttUnavailable` (the server may or may not have received it). A PUBREL is not a PUBLISH, so a QoS 2 exchange
that reached PUBREC is finished on any link.

Also: a resumed session resends no more QoS 1/2 PUBLISHes than the new link's Receive Maximum (MQTT-4.9.0-2) until the server answers some;
a client connected with an empty client identifier asks for the identifier the server assigned (§3.2.2.3.7) on every later CONNECT, so a
resumed session is found again. Server Keep Alive and Subscription Identifiers Available were already obeyed. 3.1.1 has none of this and carries
no 5.0 class (both `footprintCheck` tasks).

### Breaking (packages, M14)
Clean break, no typealiases. Module artifacts are unchanged; only package names move. Each package is owned by exactly one module.

| Package (was) | Package (now) | Module |
|---|---|---|
| `com.ditchoom.mqtt.core` (shared values: `TopicName`, `TopicFilter`, `QoS`, `PacketId`, `Failures`, frames) | `com.ditchoom.mqtt` | `mqtt-core` |
| `com.ditchoom.mqtt` (`Mqtt`, `Mqtt5`, `MqttSettings`, `connectMqtt*`, subscriptions, publishing, owner tree) | `com.ditchoom.mqtt.client` | `mqtt-machine` |
| `com.ditchoom.mqtt.machine` (`MqttMachine`, wire seam, id sets, deadlines) | `com.ditchoom.mqtt.connection` | `mqtt-machine` |
| `com.ditchoom.mqtt.v311`, `com.ditchoom.mqtt.v5` | unchanged | `mqtt-v311`, `mqtt-v5` |
| `com.ditchoom.mqtt.wire` (internal) | unchanged | `mqtt-wire` |

`com.ditchoom.mqtt.store` (with engines at `.store.log` and `.store.sqlite`) is reserved for engines; the contract and the in-memory engine are in `mqtt-machine` (below).

### Breaking (a 3.1.1 client carries no 5.0 type, S1)
`Mqtt5 : Mqtt` stays: any `Mqtt5` works where an `Mqtt` is expected. What changed is that the shared base no longer speaks 5.0's vocabulary,
so a 3.1.1-only app (`:mqtt-footprint-v311:footprintCheck`) carries no class of `com.ditchoom.mqtt.v5` (19 classes, about 59 KB of class
files before; the probe's allow-list is now empty and fails on any). The typed 5.0 view of a code is an extension in `com.ditchoom.mqtt.v5`.

| Was | Now |
|---|---|
| `Published.reason: ReasonCode` | `Published.reason: WireCode`; typed: `Published.reason5: PubAckReason` (`com.ditchoom.mqtt.v5`) |
| `PublishRefused(reason: ReasonCode)` | `PublishRefused(code: WireCode)`; typed: `PublishRefused.reason5: PubAckReason` |
| `SubscribeRefused(reason: ReasonCode)` (3.1.1's 0x80 read as `UnspecifiedError`) | `SubscribeRefused(code: WireCode)`: a `SubAckReason` on 5.0, a `SubAckReturnCode` on 3.1.1; typed: `SubscribeRefused.reason5: SubAckReason` |
| `MqttViolation.code` held `ReasonCode.X` objects | a neutral `WireCode` with the same byte and name; compare `code.wire`; typed: `MqttViolation.reason5: DisconnectReason` |
| `MqttSubscribe.withLocalDelivery / withRetainAsPublished / withRetainHandling` and the three getters (3.1.1 ignored them) | removed from `MqttSubscribe`; `Mqtt5.subscribe(request, options: SubscriptionOptions)` carries them |
| `SubAckReturnCode` (3.1.1, a plain interface) | `SubAckReturnCode : WireCode`, beside `ConnectReturnCode` |
| `com.ditchoom.mqtt.v5.TextProperty`, `BinaryProperty` | `com.ditchoom.mqtt.TextProperty`, `BinaryProperty` (`mqtt-core`; the 3.1.1 CONNECT codec uses them) |

`Mqtt.publish` / `publishTracked` take no properties on either version (they never could on 3.1.1); `Mqtt5.publish(..., properties)` is unchanged.

### Added (third-party engines, M16)
- `@MqttEngineApi` (`com.ditchoom.mqtt.connection`): a `RequiresOptIn(ERROR)` marker over the engine contracts. Implementing one needs
  `@OptIn(MqttEngineApi::class)`; an application that only connects never meets it.
- `com.ditchoom.mqtt.store`, the contract of a store for sessions and messages:
  - `MqttStoreEngineFactory.open` suspends and answers `StoreOpening`: `Opened(engine, tail)` or `Refused(why)` (`InUse`, `NewerFormat`,
    `Damaged`, `StorageFailed`). A store has one owner at a time.
  - `MqttStoreEngine` keeps entries (`EntryKind`: a message or a subscription) under an `EntryNumber` the session chooses, and notes what
    happens to them (`EntryNote`: `PeerHasIt`, `Released`, `Handled`, `Over`). `endOfPass` is the group commit. `recover` replays a
    session without its payloads and `read` gives one payload, so a queue can be looked at without loading it.
  - Answers: `Append` (`Taken`, `PassFull`, `StoreFull(limit)`, `Stopped(why)`) and `Noted`, which is never "full", so a full store can
    empty itself. It also takes every `EntryKind.Small`: identifiers, the session and subscriptions, which count in no bound. A store that fails stops for good (`StoreState.Stopped`) and nothing falls back to memory.
  - `open`, `discard`, `recover`, `read` and `close` may be called on any thread: the engine moves blocking work off it itself.
  - Constructing what only an engine says (`StoreFill.Of`, the cases of `StoreLimit`, `StoreFailure.Damaged`, `NewerFormat`, `StorageFailed`)
    needs the opt-in; reading them does not.
  - `InMemoryStore`, with `StoreBounds` (64 MiB of messages by default, as `MqttStore.inMemory`). `SessionKey`, `BrokerEndpoint` and `ClientId` are in `com.ditchoom.mqtt`.
  - `MqttStoreStopped`: the fact an observer is told once when a session's store stops.
  - `PublishResult.StillStored(why)`: this session did not send the message, and the store has it or may have it. Do not publish it again;
    open the session again and it goes out. Every `when` over `PublishResult` has one more case (a client without a store never answers it).
- New module `mqtt-testkit`: `ClientContract` (over a `ClientEngineFactory`) and `StoreEngineContract` (over a
  `StoreMediumFactory`: the storage under the store, which the suite fails, fills and cuts off at every step).
  Not yet: `BrokerContract` (it needs the server connection machine and the broker core, plan steps 2 and 4).

### Breaking (the sans-io client, `mqtt-machine`)
- **The owner tree (M13).** A `ConnectionScope` owns the `Mqtt` / `Mqtt5` client, which is the MQTT session and owns its
  subscriptions and publishes. The link is a state of the client (`Mqtt.state`: `Live`, `Waiting`, `Closed`), not a type.
- `connectMqtt(transport, connect, settings)` and `connectMqtt5(...)` on `ConnectionScope` open a client and answer it at once
  (CONNECT happens in the background); each also has a block form that ends the client with the block. They replace the
  caller-launched `Mqtt.run()` and the public `Mqtt(...)` / `Mqtt5(...)` constructors, which are gone.
- Ending the owner ends the session: a graceful end sends DISCONNECT (3.1.1 and 5.0 section 3.14) and waits, within the end's
  limit; an immediate end cuts the link and reports the operations it left as `MqttUnfinished`.
- Builds on socket 5.0 a10 (`ConnectionScope`, sans-io `save` on operations).

### Fixed (a caller that leaves sends nothing for a subscription the broker never heard of)
Subscribe while offline, cancel the caller's scope, come online: nothing is sent for that subscription (3.1.1 and 5.0). Before, the
SUBSCRIBE stayed queued in the session, went out on reconnect, and a granting SUBACK was taken back with an UNSUBSCRIBE. No public API change.

The lane now decides by what was really written and whether the session resumed (CONNACK's Session Present):

| When the caller left | On (re)connect |
|---|---|
| SUBSCRIBE never written | nothing is sent; with several readers of one filter, one SUBSCRIBE if any reader stays |
| SUBSCRIBE written, link lost before its SUBACK; the session resumed | one UNSUBSCRIBE, no second SUBSCRIBE (the broker may hold the first) |
| the same, the broker started a fresh session | nothing |
| live subscription, left while offline; the session resumed | one UNSUBSCRIBE |
| the same, a fresh session | nothing (an UNSUBSCRIBE of a lost session is worth nothing) |

The look at the readers and the drop are one compare-and-set on the filter table, so a reader that joins at the same moment is never left waiting
on a SUBSCRIBE nobody sends. A caller's place and the filter's bytes go back exactly once (a route's leaving is now claimed once, any thread).

## [3.0.0]

A breaking release: lock-free QoS 1/2 send quota (#12), any socket `Transport` through one
`MqttEndpoint`, and a current toolchain. See **Migrating from 2.x** below.

### Breaking
- **Transport injection.** `MqttConnectionOptions` (`SocketConnection`, `WebSocketConnectionOptions`,
  `QuicConnectionOptions`, `WebTransportConnectionOptions`) is replaced by
  `MqttEndpoint(host, port, transport, config, connackTimeout)`, which carries any socket `Transport`:
  TCP (default), TLS through `TransportConfig.tls`, WebSocket (`WebSocketTransport` from
  `com.ditchoom:websocket-tcp`), QUIC, WebTransport, `FallbackTransport` chains, `MemoryTransport`, or
  your own.
- The `tlsEnabled`, `tlsVerifyCerts`, `tlsVerifyHostname`, `tlsAllowExpired` and `tlsAllowSelfSigned`
  flags are removed. TLS is `TransportConfig(tls = TlsConfig(...))`.
- `MqttClient.start(scope, broker, persistence, endpoint, failover = emptyList(), ...)`: the
  `connectSingle` parameter is removed, and endpoints are passed here (a broker can no longer have zero
  endpoints). `MqttTransport`, `MqttTransportResolver`, `TcpMqttTransport`, `WebSocketMqttTransport`,
  `QuicMqttTransport`, `WebTransportMqttTransport` and `defaultSingleConnection` are removed.
  `MqttCodec` is internal.
- `MqttBroker(identifier, connectionRequest)` no longer holds `connectionOps`, and
  `Persistence.addBroker(connectionRequest)` replaces both `addBroker` overloads.
- Dependencies: `com.ditchoom:socket` is now an `api` dependency of mqtt-client (its `Transport` and
  `TransportConfig` are in the public API), and mqtt-client no longer pulls in `websocket`,
  `socket-quic-default` or `socket-webtransport`. Add the transport artifact you use.
- QoS 1/2 `publish` **suspends while offline** until a session is established and send quota is free.
  It no longer goes out ahead of the quota.
- `PublishResult.QoS1/QoS2.packetId` is a `PacketId` value class. `QoS1State` and `QoS2State` gain a
  terminal `SessionDiscarded` state for publishes the broker did not resume.
- `MqttClient.start` gains `inFlightLimit` and `timeSource` parameters. `clearMessages` is scoped to its
  broker. `pendingPublishes()` includes publishes restored from persistence.
- `ControlPacketProcessor` and `ConnectivityManager` constructors are internal, and
  `ControlPacketProcessor.publish/preparePublish` are removed.
- Android: `minSdk` 21 to **23** and `compileSdk` **37**, as required by socket 4.24.
- socket 3.10+ behaviour: a write whose `WritePolicy.Bounded` deadline expires closes the connection,
  and the client then reconnects.

### Fixed
- Concurrent QoS 1/2 publishes (#12). A single window actor owns outbound publishes and enforces the send
  quota: the smaller of `inFlightLimit` and the broker's CONNACK Receive Maximum, re-read on every
  connection, including resends of a resumed session. It frees the quota held by a session the broker
  did not resume, and suspends publishers until quota is free. One writer is the only caller of `send`.
  Packet identifiers are allocated lock-free and never collide with an id still in flight.
- A PUBLISH with an ill-formed UTF-8 string (buffer's `MalformedTextException.IllFormedBytes`) is now
  reported as `MalformedPacketException` instead of escaping as a raw exception.

### Changed
- Toolchain: Gradle **9.9.0**, AGP **9.5.1** (classic DSL through AGP 9's transitional flags), Kotlin
  **2.4.21**, KSP **2.3.13**.
- Dependencies: socket **4.26.0**, buffer **6.30.9**, websocket **2.1.1**, sqldelight 2.4.1,
  kotlinx-benchmark 0.5.0, maven-publish 0.37.0, dokka 2.3.0. Test dependencies: testcontainers
  2.0.5, JUnit 6.1.3, jazzer 0.30.0.
- A connection always reads with `ReadPolicy.UntilClosed`, whatever `TransportConfig` it is given, so an
  idle session never fails on a read deadline. `TransportConfig.connectTimeout` bounds the transport
  handshake, and `MqttEndpoint.connackTimeout` bounds the CONNACK wait.

### Added
- CI: a real-broker interop matrix (mosquitto, EMQX and HiveMQ CE, over MQTT 3.1.1 and 5, over TCP, TLS
  and WebSocket), a binary-compatibility gate (`checkKotlinAbi` with committed JVM, Android and klib
  dumps), arm64 Linux and x86_64 macOS legs, wasmJs tests, Paho conformance on linuxX64, a nightly
  stress and fuzz run, and a downstream canary against buffer, socket and websocket `main`.

### Migrating from 2.x

| 2.x | 3.0.0 |
|---|---|
| `MqttConnectionOptions.SocketConnection(host, 1883)` | `MqttEndpoint(host, 1883)` |
| `SocketConnection(host, 8883, tlsEnabled = true)` | `MqttEndpoint(host, 8883, config = TransportConfig.tlsDefault())` |
| `tlsAllowSelfSigned = true` (etc.) | `config = TransportConfig.LOW_LATENCY.copy(tls = TlsConfig(allowSelfSigned = true))` |
| `WebSocketConnectionOptions(host, 443, tlsEnabled = true, websocketEndpoint = "/mqtt")` | `MqttEndpoint(host, 443, WebSocketTransport("/mqtt", listOf("mqtt")), TransportConfig.tlsDefault())` + `com.ditchoom:websocket-tcp` |
| `QuicConnectionOptions(host, port)` | `MqttEndpoint(host, port, QuicTransport(QuicOptions(alpnProtocols = listOf("mqtt"))))` + `com.ditchoom:socket-quic-default` |
| `WebTransportConnectionOptions(host, port, endpoint = "/mqtt")` | `MqttEndpoint(host, port, WebTransportTransport(path = "/mqtt"))` + `com.ditchoom:socket-webtransport` |
| `connectionTimeout = 10.seconds` | `config = TransportConfig.LOW_LATENCY.copy(connectTimeout = 10.seconds)`, `connackTimeout = 10.seconds` |
| `persistence.addBroker(listOf(primary, backup), request)` | `persistence.addBroker(request)`, then `start(..., endpoint = primary, failover = listOf(backup))` |
| `MqttClient.start(scope, broker, persistence, connectSingle = custom)` | implement a socket `Transport` and pass it in an `MqttEndpoint` |
| `MqttTransportResolver` (e.g. QUIC on native, WebTransport on web) | `FallbackTransport(listOf(quic, webTransport, TcpTransport()))`, or choose the endpoint per platform |
| `publishResult.packetId: Int` | `publishResult.packetId.value` |

```kotlin
// 2.x
val broker = persistence.addBroker(
    MqttConnectionOptions.SocketConnection("broker.example", 8883, tlsEnabled = true),
    connectionRequest,
)
val client = MqttClient.start(scope, broker, persistence)

// 3.0.0
val broker = persistence.addBroker(connectionRequest)
val client = MqttClient.start(
    scope,
    broker,
    persistence,
    MqttEndpoint("broker.example", 8883, config = TransportConfig.tlsDefault()),
)
```

Publishing QoS 1/2 before the first CONNACK now waits for the session instead of failing or racing the
quota, so code that published and then started the client should start it first, or publish from a
coroutine it is willing to have suspended.

## [2.0.0] to [2.1.1]
### Changed
- Migrated to **buffer 6.3.0** (`ByteSource`/`ByteSink`/`ByteStream` byte-layer, `ReadPolicy`/`WritePolicy`)
  and **socket 3.8.3** (single immutable `TransportConfig`; the socket is now a `ByteStream`).
- Upgraded the toolchain to **Kotlin 2.4.0** + **KSP 2.3.9**.
- Consolidated transport selection behind a composable `MqttTransport` seam (`MqttTransportResolver` +
  per-transport implementations) so custom or alternative transports can be plugged in.
- Persistent connections now use `ReadPolicy.UntilClosed`; the CONNECT handshake is explicitly bounded.
- License changed to **MIT** (a `LICENSE` file and consistent POM metadata are now published).

### Added
- Experimental **QUIC** (`QuicConnectionOptions` / `QuicMqttTransport`) and **WebTransport**
  (`WebTransportConnectionOptions` / `WebTransportMqttTransport`) transports, each tunneling MQTT over a
  single bidirectional stream. QUIC is native-only; WebTransport works everywhere including the browser
  (the web substitute for QUIC, since there is no raw UDP on the web). Not integration-tested against a
  broker — neither mapping is standardized.
- Codec wire-format snapshot gate (`com.ditchoom.buffer.codec-schema`) on the model modules; a committed
  baseline fails the build on any breaking wire-format drift.
- `linuxArm64` target re-enabled and published; `linuxX64Test` added to CI.
- **WebSocket** transport (via **websocket 2.0.2**, built on buffer 6) with TLS and permessage-deflate.

## [1.2.0]

Baseline release. See the Git history for changes prior to this changelog.

[Unreleased]: https://github.com/DitchOoM/mqtt/compare/v1.2.0...HEAD
[1.2.0]: https://github.com/DitchOoM/mqtt/releases/tag/v1.2.0
