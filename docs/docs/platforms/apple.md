---
title: Apple (iOS, macOS, tvOS, watchOS)
---

# Apple (iOS, macOS, tvOS, watchOS)

Supported on the Apple targets that socket builds.

- **Transport**: TCP and TLS through `NWConnection` (Network.framework). QUIC is quiche, with the client's datagrams on
  `NWConnection`. WebSocket is a separate module, see [Transports](../recipes/transports.md).
- **Store**: in memory, see [Stores](../core-concepts/persistence.md).
- **Buffers**: `NSData`, passed straight to the socket.
- The tests run on macOS and the iOS simulator here; tvOS and watchOS are built.
