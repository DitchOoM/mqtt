package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import kotlin.jvm.JvmInline

/*
 * The codec seam: the only way the machine reaches packet bytes. Wire311.kt and Wire5.kt implement it over the
 * codecs mqtt-wire generates from its schemas (GeneratedWire.kt holds the framing both share). Every decode reads the
 * whole packet at the input's position without moving it and throws MqttDecodeException for a malformed one.
 */

/** How an orderly close makes the server forget the client's session. */
internal enum class Forgetting {
    /** It does not: the app chose a session start (or an expiry) of its own, or a store keeps the session. */
    Never,

    /** DISCONNECT carries Session Expiry Interval 0 (5.0). */
    InDisconnect,

    /** A short second connection: CONNECT with Clean Session = 1, then DISCONNECT (3.1.1 has no expiry to lower). */
    ByCleanConnect,
}

/** What a DISCONNECT says of the session behind its link. */
internal enum class SessionWord {
    /** What the session's own plan says: it goes on, or ends, as CONNECT asked. */
    Plan,

    /** The app leaves for good: the broker is told to forget the session now (5.0: Session Expiry Interval 0). 3.1.1's DISCONNECT has no such word. */
    Ends,
}

/** How long the client's half of the session lives, which decides what close means. */
internal enum class StateLives {
    /** As long as the client: an orderly close ends the session. */
    WithClient,

    /** In a store: a close only means "away", and the server goes on queueing. */
    InStore,
}

/** What the client does with the link on which the server broke a rule. */
internal enum class AfterViolation {
    /** DISCONNECT with the reason, then close (5.0 section 4.13). */
    SayWhy,

    /** Close (3.1.1 [MQTT-4.8.0-1]): its DISCONNECT has no reason and would say that the end is a clean one. */
    JustClose,
}

/** What a client that holds no session does with one the server says is present. */
internal enum class StaleSession {
    /** The server broke a rule: the link is closed (5.0 [MQTT-3.2.2-4]). */
    Refused,

    /** One clean connect wipes it, then the client's own session begins (3.1.1's default). */
    Wiped,

    /**
     * It is taken over, with what the server queued for it and the subscriptions it holds, once PUBREL for each identifier this client
     * may use is answered with PUBCOMP: the server may hold such an identifier from a QoS 2 message of the session's earlier half, and
     * until PUBREL a new PUBLISH under it is a repetition ([MQTT-4.3.3-2]), swallowed. 3.1.1 `AlwaysResume`, with a store or without.
     */
    Released,

    /** It is the client's own, which it holds the half of: it goes on. Never a wire's answer. */
    TakenOver,
}

/** One protocol version's packets, as the machine needs them. [C] is the version's end code. */
internal interface Wire<C> {
    val version: ProtocolVersion

    /** This version's names for the reason bytes of publishes and subscribes. */
    val reasons: Reasons

    /** The keep alive asked for in CONNECT, in seconds; 0 turns it off. */
    val keepAliveSeconds: Int

    /** How many unacknowledged QoS 1/2 PUBLISHes we accept at once (5.0: our Receive Maximum). */
    val inboundWindow: Int

    /** What a PUBLISH past [inboundWindow] is. */
    val pastWindow: PastWindow

    fun connectSize(start: SessionStart): Int

    /** The Clean Start the CONNECTs ask for until a link is accepted (and the first one). */
    val firstStart: SessionStart

    /** The Clean Start the CONNECTs ask for once a link was accepted. */
    val laterStart: SessionStart

    /** How an orderly close makes the server forget the session. The one place that decides it. */
    val forgetting: Forgetting

    /** How the app, when it ends the session for good, makes the server forget it: whatever the store or the session policy says. */
    val endsSessionBy: Forgetting

    val afterViolation: AfterViolation

    /** What a CONNACK with Session Present is while this client holds nothing: the session of an earlier process. */
    val staleSession: StaleSession

    /**
     * Whether the session of a CONNECT that asks for [start] outlives its connection: as the CONNECT asks and, once its CONNACK is
     * read, as the server granted it.
     */
    fun outlivesLink(start: SessionStart): Boolean

    /** Writes CONNECT asking for [start]: [sessionStart] normally, [SessionStart.Clean] once the server's CONNACK contradicted the session. */
    fun writeConnect(
        out: WriteBuffer,
        start: SessionStart,
    )

    /**
     * The next packet at [input]'s position: its type and size once all of it is there and within [maxBytes], else how
     * many bytes it needs. The decodes below read the packet the last peek found.
     *
     * @throws com.ditchoom.mqtt.MqttDecodeException for a malformed fixed header or one past [maxBytes].
     */
    fun peek(
        input: ReadBuffer,
        maxBytes: Int,
    ): WirePeek

    /** The kind of the packet [input] holds the start of, when the stream ends inside it (0 inside a fixed header). */
    fun truncatedKind(input: ReadBuffer): FrameKind

    fun connAck(input: ReadBuffer): ConnAckView

    /** The typed refusal of a CONNACK whose [ConnAckView.reason] is a failure: one that passes, or one that does not. */
    fun refusal(reason: Int): Failure

    fun publishDelivery(input: ReadBuffer): Delivery

    /** Where the parts of the whole PUBLISH at [input]'s position are, for the handler; reads, copies nothing. */
    fun inbound(input: ReadBuffer): InboundView

    /** The PUBLISH of ours that [packet] holds, whole from position 0, as a store gave it back. Reads the header the last [peek] found. */
    fun stored(packet: PlatformBuffer): StoredPublish

    /** PUBACK, PUBREC, PUBREL or PUBCOMP: the identifier and the reason (0 on 3.1.1). */
    fun ack(input: ReadBuffer): AckView

    /** SUBACK or UNSUBACK: the identifier and one raw code per entry (UNSUBACK on 3.1.1 has none). */
    fun listAck(input: ReadBuffer): ListAckView

    /** Whether [raw] is a code this version defines for a [type] (SubAck or UnsubAck) entry; any other byte is reserved. */
    fun definedListCode(
        type: PacketType,
        raw: Int,
    ): Boolean

    /** A PINGRESP's (or 3.1.1's other empty packets') length check. */
    fun checkEmpty()

    /** How a server DISCONNECT ends the link (3.1.1 servers do not send one; one that does ends the link as finished). */
    fun disconnect(input: ReadBuffer): End

    fun ackSize(reason: Int): Int

    /** Writes a PUBACK, PUBREC, PUBREL or PUBCOMP. [reason] is dropped on 3.1.1. */
    fun writeAck(
        out: WriteBuffer,
        type: PacketType,
        id: Int,
        reason: Int,
    )

    fun writePingRequest(out: WriteBuffer)

    fun disconnectSize(
        reason: C,
        session: SessionWord,
    ): Int

    fun writeDisconnect(
        out: WriteBuffer,
        reason: C,
        session: SessionWord,
    )

    /** Our orderly end's code, and the one we send for a broken rule. */
    val normal: C

    fun violation(failure: DecodeFailure): C

    /** The code for a packet a client never receives. */
    val protocolError: C

    /** The code a server broke our announced window with (5.0: Receive Maximum exceeded). */
    val windowExceeded: C

    /** How many Topic Aliases we accept from the server (5.0: our CONNECT's Topic Alias Maximum); 0 on 3.1.1, which has none. */
    val topicAliasMaximum: Int

    /** The Topic Alias the whole PUBLISH at [input]'s position carries, 0 when it has none (always on 3.1.1). */
    fun topicAlias(input: ReadBuffer): Int

    /** The code for a Topic Alias past our maximum (5.0: Topic Alias invalid). */
    val topicAliasInvalid: C

    /**
     * Whether this link's server routes by Subscription Identifier: 5.0 until a CONNACK says Subscription Identifiers
     * Available is 0 (§3.2.2.3.12); never on 3.1.1. Lane.
     */
    val subscriptionIds: SubscriptionIds

    /**
     * What the server's last CONNACK limited this client to (5.0 §3.2.2.3: Maximum QoS, Retain Available, Maximum Packet
     * Size, Topic Alias Maximum, Wildcard and Shared Subscription Available); [LinkLimits.None] on 3.1.1, which has none.
     * Read right after the CONNACK is decoded. Lane.
     */
    val serverLimits: LinkLimits

    /**
     * The Subscription Identifiers (§3.3.2.3.8) the whole PUBLISH at [input]'s position carries, written to the front of
     * [into]; how many, 0 when it carries none (always on 3.1.1), or [IDS_UNKNOWN] when it carries more than [into] holds
     * or its properties cannot be read: the caller then matches by filter. Allocates nothing.
     *
     * @throws com.ditchoom.mqtt.MqttDecodeException for an identifier the specification forbids: 0 (a Protocol Error,
     * §3.3.2.3.8) or a variable byte integer longer than four bytes (Malformed Packet, §1.5.5). Walked even when the link's
     * server announced no Subscription Identifiers: a value out of range is a violation either way.
     */
    fun subscriptionIds(
        input: ReadBuffer,
        view: InboundView,
        into: IntArray,
    ): Int
}

/** Whether routing by Subscription Identifier is on for the current link. */
internal enum class SubscriptionIds { Supported, Unsupported }

/** [Wire.subscriptionIds]: the identifiers could not all be read, so the PUBLISH is routed by its topic. */
internal const val IDS_UNKNOWN = -1

/**
 * The Subscription Identifiers of the inbound PUBLISH being handed over, read once by the machine's walk of its property
 * block ([Wire.subscriptionIds], which also refuses a malformed one) and consumed by whoever routes it: a PUBLISH's
 * properties are walked once per message, not once to check and again to route. Lane-confined; one per machine, valid
 * only for the call it is passed to. [count] is as [Wire.subscriptionIds] answers it: the number held in [values], 0 for
 * none, or [IDS_UNKNOWN] when the PUBLISH is routed by its topic.
 */
internal class CarriedIds(
    size: Int,
) {
    val values = IntArray(size)
    var count = 0

    companion object {
        /** More identifiers than this on one PUBLISH are routed by topic: a broker names one per overlapping filter. */
        const val MAX = 16

        /** A PUBLISH that carries none: what a message that is not read from the wire again (3.1.1, a held one) is passed. */
        val NONE = CarriedIds(0)
    }
}

/**
 * What a 5.0 SUBSCRIBE reads when it is written: whether the link's CONNACK allowed Subscription Identifiers. One per
 * client, set by the lane as each CONNACK is read; a SUBSCRIBE queued before the link is up takes its answer.
 */
internal class IdSupport(
    internal var current: SubscriptionIds,
) {
    companion object {
        /** For a body built with no client: never writes an identifier. */
        val Never: IdSupport = IdSupport(SubscriptionIds.Unsupported)
    }
}

/** What a PUBLISH past the inbound window is: a broken rule (5.0 announces the window) or one to hold (3.1.1). */
internal enum class PastWindow { Violation, Held }

/** What a PUBLISH body writes; sized once, when built, so writing it never refuses. */
internal interface PublishBody {
    /** Bytes the PUBLISH takes; refusals (a bad topic, too large) are thrown when the body is built. */
    val size: Int

    /** Bytes of application payload it carries. */
    val payloadBytes: Int

    /** Whether the PUBLISH asks the server to retain it. */
    val retain: Retain

    /** The Topic Alias it carries (§3.3.2.3.4), 0 when none (always on 3.1.1). */
    val topicAlias: Int

    /** How long it may wait before it is stale (5.0 Message Expiry Interval, §3.3.2.3.3); [Lifetime.Forever] on 3.1.1 and when none was set. */
    val lifetime: Lifetime

    /** What the next [write]s carry as the Message Expiry Interval: the seconds left of [lifetime]. Not for a [Lifetime.Forever] body. */
    fun remaining(seconds: Long)

    fun write(
        out: WriteBuffer,
        delivery: Delivery,
    )
}

/** A PUBLISH whose header can be written without its payload: what a store gets is written around the payload where it lies. */
internal interface HeadedBody : PublishBody {
    /** The size of this PUBLISH with no payload. */
    val emptySize: Int

    /** Writes this PUBLISH as if it had no payload. */
    fun writeEmpty(
        out: WriteBuffer,
        delivery: Delivery,
    )
}

/** What a SUBSCRIBE or UNSUBSCRIBE body writes. */
internal interface ListBody {
    val type: PacketType
    val size: Int

    /** What its filters use, for the server's Wildcard and Shared Subscription Available. */
    val use: FilterUse

    fun write(
        out: WriteBuffer,
        id: Int,
    )
}

/** A [Wire.peek] answer: a whole packet's type nibble (bits 32-35) and size (bits 0-31), or minus the bytes it needs. */
@JvmInline
internal value class WirePeek(
    val raw: Long,
) {
    inline fun <R> fold(
        ready: (type: PacketType, totalBytes: Int) -> R,
        needAtLeast: (bytes: Int) -> R,
    ): R = if (raw >= 0) ready(PacketType.entries[(raw ushr 32).toInt() - 1], raw.toInt()) else needAtLeast((-raw).toInt())

    companion object {
        fun ready(
            type: PacketType,
            totalBytes: Int,
        ): WirePeek = WirePeek((type.nibble.toLong() shl 32) or totalBytes.toLong())

        fun needAtLeast(bytes: Int): WirePeek = WirePeek(-bytes.toLong())
    }
}

/** A decoded CONNACK. Bits 0-7 the reason, 8 session present, 16-31 the server's Receive Maximum, 32-48 keep alive + 1. */
@JvmInline
internal value class ConnAckView(
    val raw: Long,
) {
    val reason: Int get() = (raw and 0xFF).toInt()
    val accepted: Boolean get() = reason == 0
    val sessionPresent: Boolean get() = raw and 0x100L != 0L
    val receiveMaximum: Int get() = ((raw ushr 16) and 0xFFFF).toInt()

    /** The keep alive to keep: the server's when it set one, else the given one. */
    fun keepAlive(asked: Int): Int {
        val server = ((raw ushr 32) and 0x1FFFF).toInt()
        return if (server == 0) asked else server - 1
    }

    companion object {
        /** [serverKeepAlive] is -1 when the server set none. */
        fun of(
            reason: Int,
            sessionPresent: Boolean,
            receiveMaximum: Int,
            serverKeepAlive: Int,
        ): ConnAckView =
            ConnAckView(
                reason.toLong() or (if (sessionPresent) 0x100L else 0L) or (receiveMaximum.toLong() shl 16) or
                    ((serverKeepAlive + 1).toLong() shl 32),
            )
    }
}

/**
 * Where an inbound PUBLISH's parts sit, counted from its first byte: bits 0-27 the payload's offset, 28-43 the topic's
 * length, 44-46 the topic's offset, 47-50 the fixed header's flags (DUP, QoS, RETAIN).
 */
@JvmInline
internal value class InboundView(
    val raw: Long,
) {
    val payloadOffset: Int get() = (raw and 0x0FFF_FFFF).toInt()
    val topicLength: Int get() = ((raw ushr 28) and 0xFFFF).toInt()
    val topicOffset: Int get() = ((raw ushr 44) and 0x7).toInt()
    val flags: Int get() = ((raw ushr 47) and 0xF).toInt()

    companion object {
        fun of(
            flags: Int,
            topicOffset: Int,
            topicLength: Int,
            payloadOffset: Int,
        ): InboundView =
            InboundView(
                payloadOffset.toLong() or (topicLength.toLong() shl 28) or (topicOffset.toLong() shl 44) or (flags.toLong() shl 47),
            )
    }
}

/** A decoded PUBACK, PUBREC, PUBREL or PUBCOMP: identifier in bits 0-15, reason in 16-23. */
@JvmInline
internal value class AckView(
    val raw: Int,
) {
    val id: Int get() = raw and 0xFFFF
    val reason: Int get() = raw ushr 16
}

/** A decoded SUBACK or UNSUBACK. */
internal class ListAckView(
    val id: Int,
    val codes: IntArray,
)
