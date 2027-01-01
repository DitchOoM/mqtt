---
title: Addresses and settings
---

# Addresses and settings

## The address

| Text | Means |
|---|---|
| `mqtt://host` | Clear text, port 1883 |
| `mqtt://host:1884` | Clear text, port 1884 |
| `mqtts://host` | TLS, port 8883 |
| `mqtt://[::1]:1883` | An IPv6 address, in brackets |

The scheme may be in any case. Nothing else is an address: a user or a password in it, a path, a query, a fragment, a percent sign, an unknown
scheme, no scheme and an IPv6 literal without brackets are each refused with a named `BadMqttAddress`, and nothing is dialled. An address
ends up in logs, so the login is not in it: it goes in the CONNECT (`withCredentials`). The port never decides about TLS, so
`mqtt://host:8883` is clear text.

To build one without text, use `MqttAddress.plain(dial)` or `MqttAddress.secure(dial, tls)`. `MqttAddress.parse(text)` answers the address or why there is none.
`secure` takes a `TlsConfig` of socket: the default checks the certificate as the system does, and a config of your own can name roots or a
client certificate.

For a connection that is not plain TCP or TLS, give `connectMqtt` a `Transport`: see [Transports](../recipes/transports.md).

## The CONNECT

`Mqtt311Connect(clientId)` and `Mqtt5Connect(clientId)` have defaults (60 seconds keep alive, `SessionPolicy.Automatic`, no will, no login) and a
`with…` for each of: the keep alive, the session policy, the will and the credentials. What the session policy asks of the broker is on the
[sessions](./sessions.md) page.

## The settings

`MqttSettings.Default` is right for most clients. Each `with…` answers a new value:

```kotlin region=settings
val settings =
    MqttSettings.Default
        .withConnAckWithin(5.seconds)
        .withCloseWithin(2.seconds)
val mqtt =
    connectMqtt("mqtt://broker.example.com", Mqtt311Connect("sensor-7"), settings)
        .fold({ it }, { error("not opened: $it") })
```

| Setting | Default | Meaning |
|---|---|---|
| `limits` | `Limits.Default` | Publishes waiting for answers (at least 3) and the inbound window |
| `reconnect` | `MqttReconnect.Default` | When to dial again after a link ends: exponential backoff within 30 dials a minute |
| `connAckWithin` | 15 s | How long CONNECT waits for CONNACK |
| `closeWithin` | 5 s | How long `close()` waits for the link to end, and for handlers at work when there is a store |
| `unmatched` | `Unmatched.AckAndCount` | What happens to a message no subscription matched |
| `peer` | strict | Which server rules may be broken without ending the link, and the observer that is told |

A timeout for reads is not a setting: an idle session is not an error, and the keep alive finds a dead link.
