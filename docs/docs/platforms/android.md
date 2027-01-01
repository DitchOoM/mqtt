---
title: Android
---

# Android

Supported, and it shares the JVM code.

- **Transport**: TCP and TLS through socket, on owned selector loops. WebSocket and QUIC are separate modules, see [Transports](../recipes/transports.md).
- **Store**: in memory, see [Stores](../core-concepts/persistence.md).
- **minSdk** 23. Compiled against SDK 37.
- The unit tests run on the host JVM (`./gradlew testDebugUnitTest`). The QUIC test there uses the desktop natives of `quic-quiche`.

Every call is safe from the main thread. Tie the scope you open the client on to whatever owns its lifetime.
