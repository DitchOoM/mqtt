package com.ditchoom.mqtt.client

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.HostProblem
import com.ditchoom.address.Port
import com.ditchoom.address.PortParse
import com.ditchoom.address.PortProblem
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig

/**
 * Where a broker is, over TCP: `mqtt://host[:port]` is clear text (port 1883 when none is given) and `mqtts://host[:port]` is TLS (8883).
 * The scheme says whether TLS is used, and nothing else does: a port never decides. There are no other spellings.
 *
 * A login is not part of an address, because an address ends up in logs: [parse] refuses one ([BadMqttAddress.LoginInAddress]); the login
 * goes in the CONNECT (`withCredentials`). A path, a query or a fragment is refused too. A connection that is not plain TCP or TLS
 * (QUIC, WebSocket, one of your own) is opened with a [Transport], as before.
 */
public sealed class MqttAddress private constructor(
    /** The host and the port to dial. */
    public val broker: Dial.HostPort,
) {
    /** `mqtt://`: the bytes go as they are. */
    public class Plain internal constructor(
        broker: Dial.HostPort,
    ) : MqttAddress(broker) {
        override fun equals(other: Any?): Boolean = other is Plain && other.broker == broker

        override fun hashCode(): Int = broker.hashCode()

        override fun toString(): String = "mqtt://$broker"
    }

    /** `mqtts://`: TLS, with the certificate check and the other choices of [tls]. */
    public class Secure internal constructor(
        broker: Dial.HostPort,
        public val tls: TlsConfig,
    ) : MqttAddress(broker) {
        /** This address with the TLS of [tls]: how a server is trusted by a root of its own, or presents a client certificate. */
        public fun withTls(tls: TlsConfig): Secure = Secure(broker, tls)

        override fun equals(other: Any?): Boolean = other is Secure && other.broker == broker && other.tls == tls

        override fun hashCode(): Int = 31 * broker.hashCode() + tls.hashCode()

        override fun toString(): String = "mqtts://$broker"
    }

    /** The TCP transport of this address, on the owner's [config]. */
    internal fun transport(config: TransportConfig): Transport =
        TcpConnection.transport(
            broker,
            when (this) {
                is Plain -> ClientTls.Plaintext
                is Secure -> tls
            },
            config = config,
        )

    public companion object {
        /** IANA's port for MQTT over TCP. */
        public val DefaultPlainPort: Port = Port(1883)

        /** IANA's port for MQTT over TLS. */
        public val DefaultSecurePort: Port = Port(8883)

        /** Clear text to [broker]. */
        public fun plain(broker: Dial.HostPort): Plain = Plain(broker)

        /** TLS to [broker], checking the certificate as [tls] says: by default as the system does. */
        public fun secure(
            broker: Dial.HostPort,
            tls: TlsConfig = TlsConfig.Default,
        ): Secure = Secure(broker, tls)

        /** The address [text] names, or why it names none. Never throws. */
        public fun parse(text: String): Outcome<MqttAddress, BadMqttAddress> {
            val schemeEnd = text.indexOf("://")
            if (schemeEnd < 0) return Outcome.failed(BadMqttAddress.NoScheme)
            val scheme = text.substring(0, schemeEnd)
            val secure =
                when {
                    scheme.equals("mqtt", ignoreCase = true) -> false
                    scheme.equals("mqtts", ignoreCase = true) -> true
                    else -> return Outcome.failed(BadMqttAddress.UnknownScheme(scheme.take(MAX_SCHEME)))
                }
            val rest = text.substring(schemeEnd + 3)
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
            // Checked before anything is parsed or kept, so that no failure can hold a password.
            if ('@' in authority) return Outcome.failed(BadMqttAddress.LoginInAddress)
            if (authority.isEmpty()) return Outcome.failed(BadMqttAddress.NoHost)
            if (authorityEnd >= 0) return Outcome.failed(BadMqttAddress.PathOrQuery)
            val (hostText, portText) =
                when (val split = split(authority)) {
                    is Split.Of -> split.host to split.port
                    is Split.Not -> return Outcome.failed(split.why)
                }
            if (hostText.isEmpty() || hostText == "[]") return Outcome.failed(BadMqttAddress.NoHost)
            val host =
                when (val parsed = Host.parse(hostText)) {
                    is HostParse.Parsed -> parsed.host
                    is HostParse.Invalid -> return Outcome.failed(BadMqttAddress.BadHost(parsed.problem))
                }
            val port =
                if (portText == null) {
                    if (secure) DefaultSecurePort else DefaultPlainPort
                } else {
                    when (val parsed = Port.parse(portText)) {
                        is PortParse.Parsed -> parsed.port
                        is PortParse.Invalid -> return Outcome.failed(BadMqttAddress.BadPort(parsed.problem))
                    }
                }
            val broker = Dial(host, port)
            return Outcome.ok(if (secure) Secure(broker, TlsConfig.Default) else Plain(broker))
        }

        private const val MAX_SCHEME = 16

        private sealed interface Split {
            class Of(
                val host: String,
                val port: String?,
            ) : Split

            class Not(
                val why: BadMqttAddress,
            ) : Split
        }

        /** The host (brackets kept for an IPv6 address) and the text after its colon, which is null when there is none. */
        private fun split(authority: String): Split {
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) return Split.Not(BadMqttAddress.BadHost(HostProblem.BadIpv6(authority.length)))
                val after = authority.substring(close + 1)
                return when {
                    after.isEmpty() -> Split.Of(authority, null)
                    after.startsWith(':') -> Split.Of(authority.substring(0, close + 1), after.substring(1))
                    else -> Split.Not(BadMqttAddress.BadHost(HostProblem.BadIpv6(close + 1)))
                }
            }
            val colon = authority.indexOf(':')
            if (colon < 0) return Split.Of(authority, null)
            // An IPv6 address with a port is bracketed (RFC 3986 section 3.2.2); `::1:1883` would be ambiguous.
            if (authority.indexOf(':', colon + 1) >= 0) return Split.Not(BadMqttAddress.UnbracketedIpv6)
            return Split.Of(authority.substring(0, colon), authority.substring(colon + 1))
        }
    }
}

/** Why a text is no [MqttAddress]. None of the cases holds the text, so no failure can leak a password that was written into it. */
public sealed interface BadMqttAddress : MqttFailure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    /** No `mqtt://` or `mqtts://` in front. */
    public data object NoScheme : BadMqttAddress

    /** The scheme is [scheme] (at most 16 characters of it), and only `mqtt` and `mqtts` are spelled: no `tcp://`, `ssl://` or `mqtt+tls://`. */
    public class UnknownScheme(
        public val scheme: String,
    ) : BadMqttAddress {
        override fun equals(other: Any?): Boolean = other is UnknownScheme && other.scheme == scheme

        override fun hashCode(): Int = scheme.hashCode()

        override fun toString(): String = "Failure/Mqtt/BadMqttAddress.UnknownScheme($scheme)"
    }

    /** A user or a password stands in the address (`user:secret@host`): give the login to the CONNECT instead. */
    public data object LoginInAddress : BadMqttAddress

    /** There is no host after the scheme. */
    public data object NoHost : BadMqttAddress

    /** A path, a query or a fragment follows the host and the port: an MQTT broker has none. */
    public data object PathOrQuery : BadMqttAddress

    /** An IPv6 address with a colon-separated port must be in brackets: `mqtt://[::1]:1883`. */
    public data object UnbracketedIpv6 : BadMqttAddress

    /** The host is none, for [problem]. */
    public class BadHost(
        public val problem: HostProblem,
    ) : BadMqttAddress {
        override fun equals(other: Any?): Boolean = other is BadHost && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "Failure/Mqtt/BadMqttAddress.BadHost($problem)"
    }

    /** The port is none, for [problem]. */
    public class BadPort(
        public val problem: PortProblem,
    ) : BadMqttAddress {
        override fun equals(other: Any?): Boolean = other is BadPort && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "Failure/Mqtt/BadMqttAddress.BadPort($problem)"
    }
}
