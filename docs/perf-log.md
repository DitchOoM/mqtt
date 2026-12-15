# Performance log

Newest first. Each row: what changed, the old and new numbers, three interleaved rounds (old, new, old, new, old, new), JDK 25, ParallelGC 1 GiB heap, a loaded Mac Studio (spread is shown).

## 2026-12-14: memory is a context parameter; a subscription's filter is encoded once into the connection's memory

Old = `3ccf933`, new = this change.

| Row | Old | New | Change |
|---|---|---|---|
| `bench.RoutingKt` lent bytes vs the filter set, ns/msg (median of 3 rounds, 15 each) | 384 / 379 / 384 | 258 / 257 / 261 | 33% faster, 0 B/msg both |
| `bench.RoutingKt` batch (1 check per pass), ns/msg | 362 / 355 / 358 | 246 / 243 / 244 | 32% faster, 0 B/msg both |
| `bench.RoutingKt` String + tree (the A/A control), ns/msg | 496-497 | 501-509 | same (noise 1-2%) |
| `bench.MainKt` v311 PUBLISH 16 B encodeInto, ns | 18.0-19.5 | 20.9-21.2 | +3 ns, 0 B/msg both |
| v5 PUBLISH 16 B encodeInto, ns | 20.4-21.0 | 22.7-23.9 | +2-3 ns, 0 B/msg both |
| v311 PUBLISH 1 KiB encodeInto, ns | 25.3-27.7 | 30.2-30.4 | +3-5 ns, 0 B/msg both |
| v5 PUBLISH 1 KiB encodeInto, ns | 28.4-29.1 | 32.9-33.0 | +4 ns, 0 B/msg both |
| v5 PUBLISH alias 16 B encodeInto, ns | 16.7-18.4 | 25.4-25.5 | +7-9 ns, 0 B/msg both |
| JMH `publishEncodeGenerated` 16 B / 1 KiB, ops/s | 35.2M-33.3M / 23.2-27.8M | 31.9-35.3M / 23.6-24.5M | same within spread |
| JMH `publishEncodeHandWritten` 16 B / 1 KiB, ops/s | 55.0-57.7M / 40.3-40.9M | 36.8-37.6M / 31.9-33.9M | 33% / 20% slower |

Cause of the encode rows: a `TopicName` used to hold its UTF-8 bytes and a publish copied them; it now holds the text and a publish
transcodes it into the outgoing run (`WriteBuffer.writeString`). That is the decision (no managed heap copy of a topic, no per-topic
buffer to give back), and it allocates nothing. Tried and rejected: a per-char `writeByte` loop for ASCII topics (2x slower still,
44-62 ns), and `Charset.ASCII` (the same). The alias row pays most because the topic is written beside a property block.

Routing is faster because a subscription's filter is now bytes in the connection's memory (`EncodedTopic`), matched against the
frame's bytes with no String and no tree; the `lent bytes` arm no longer needs a `TopicFilter`'s own bytes.
