---
sidebar_position: 1
slug: /
title: Introduction
---

# MQTT for Kotlin

An MQTT 3.1.1 and 5.0 client for Kotlin Multiplatform. It runs on the JVM, Android, Apple platforms, Node.js and Linux, and on any
reliable byte stream: TCP, TLS, WebSocket, one QUIC stream, or a transport you write.

This is an alpha, on socket `5.0.0-alpha21` and buffer `7.0.0-alpha16`. The API can still change between alphas; the
[changelog](https://github.com/DitchOoM/mqtt/blob/main/CHANGELOG.md) says how, and [Migration](./migration.md) says what changed
from 3.0.0.

## How it fits together

- `connectMqtt` opens a client on a `ConnectionScope`, the owner that socket gives every connection. The client ends when the scope ends.
- The client (`Mqtt`) dials in the background, keeps its session across reconnects and answers every call with a result you match on.
- The protocol is a sans-io machine: bytes and time go in, bytes come out. The transport under it is a `Transport` of socket. Nothing
  in the client names TCP, so the same client runs on a WebSocket or a QUIC stream.
- A store (`MqttStore`) keeps the session when the client ends: the publishes not finished, the subscriptions and the received messages
  nobody could handle yet.

## Where next

- [Getting started](./getting-started.md): install, connect, subscribe, publish.
- Core concepts: [the client](./core-concepts/mqtt-client.md), [addresses and settings](./core-concepts/connection-options.md),
  [stores](./core-concepts/persistence.md), [sessions](./core-concepts/sessions.md).
- Recipes: [transports](./recipes/transports.md), [quality of service](./recipes/quality-of-service.md),
  [reconnecting](./recipes/reconnection-and-high-availability.md), [typed payloads](./recipes/typed-payloads.md),
  [generated APIs](./recipes/generated-apis.md).
