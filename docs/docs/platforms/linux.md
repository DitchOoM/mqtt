---
title: Linux
---

# Linux

Supported on `linuxX64` and `linuxArm64`.

- **Transport**: TCP and TLS through socket's native engine. WebSocket and QUIC are separate modules, see [Transports](../recipes/transports.md).
- **Store**: in memory, see [Stores](../core-concepts/persistence.md).
- **Buffers**: native memory, passed straight to the socket.
- The tests run on `linuxX64`.
