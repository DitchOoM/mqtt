---
title: JVM
---

# JVM

Supported. MQTT 3.1.1 and 5.0, reconnection and stores work on the JVM.

- **Transport**: TCP and TLS through socket. On Linux, macOS and Android it runs on owned selector loops over non-blocking channels; elsewhere on NIO2.
  WebSocket and QUIC are separate modules, see [Transports](../recipes/transports.md).
- **Store**: in memory, see [Stores](../core-concepts/persistence.md).
- **Buffers**: `ByteBuffer`, passed straight to the socket.
- **JDK**: built with JDK 21.
