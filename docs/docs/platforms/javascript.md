---
title: JavaScript (Node.js and browser)
---

# JavaScript (Node.js and browser)

- **Node.js**: TCP and TLS through the `net` and `tls` modules, and WebSocket over them. The tests run on Node (`jsNodeTest`, `wasmJsNodeTest`).
  The websocket module has no wasmJs target, and neither target has QUIC.
- **Browser**: no sockets, so `mqtt://` and `mqtts://` cannot be dialled there. The library compiles for the browser, and the tests that
  need a socket are left out there. A transport of your own can carry it.
- **Store**: in memory, see [Stores](../core-concepts/persistence.md).
- **Buffers**: `ArrayBuffer`, passed straight through.
