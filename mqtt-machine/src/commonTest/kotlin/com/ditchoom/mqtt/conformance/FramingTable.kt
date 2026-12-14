package com.ditchoom.mqtt.conformance

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.wire.Mqtt311Frames
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter
import com.ditchoom.sansio.testkit.conformance.script

/** What one `peek` of the bytes held so far answered. */
private sealed interface Peeked {
    data class Ready(
        val line: String,
    ) : Peeked

    data class Need(
        val bytes: Int,
    ) : Peeked

    data class Refused(
        val failure: String,
    ) : Peeked
}

/**
 * Packet framing, one row per rule of the fixed header (3.1.1 and 5.0 section 2.1 and 2.2): the remaining length's
 * varint at every width and at its largest value, its malformed forms, the receiver's packet-size limit, and the flag
 * nibble of every packet type against the spec's table of reserved bits. Every row runs on the generated framing the
 * client reads with and on the hand-written `MqttFrames` of mqtt-core, and fails when the two disagree.
 */
internal abstract class FramingTable(
    private val version: ProtocolVersion,
) : ConformanceTable<Events>(if (version == ProtocolVersion.V311) "mqtt311-framing" else "mqtt5-framing") {
    // A row opens a buffer for the bytes held, and re-peeks it after every arrival: the cost is the arrivals.
    override val workBudget get() = WorkBudget(base = 64, perByte = 24)

    private val spec = if (version == ProtocolVersion.V311) MQTT_311 else MQTT_5
    private val v5 = version == ProtocolVersion.V5

    private fun clause(
        clause: String,
        rule: String,
    ) = CaseId.OasisClause(spec, clause, rule)

    /** The statement a flag nibble of [type] is held to: the receiver's rule of 3.1.1, the packet's own rule, or the table's. */
    private fun flagStatement(type: Int): String =
        when (type) {
            3 -> "MQTT-3.3.1-4"
            6 -> "MQTT-3.6.1-1"
            8 -> "MQTT-3.8.1-1"
            10 -> "MQTT-3.10.1-1"
            14 -> "MQTT-3.14.1-1"
            15 -> if (v5) "MQTT-3.15.1-1" else "§2.1.2"
            0 -> "§2.1.2"
            else -> if (v5) "MQTT-2.1.3-1" else "MQTT-2.2.2-2"
        }

    private fun frame(
        type: String,
        flags: Int,
        remaining: Int,
        header: Int,
    ) = "Frame($type flags=$flags remaining=$remaining total=${header + remaining})"

    /** Every first byte against the spec's table of fixed header flags (Table 2.2, 5.0 Table 2.2), at remaining length zero. */
    private val flagRows: List<Case<Events>> =
        (0..15).flatMap { type ->
            (0..15).map { flags ->
                val name = typeName(type)
                val first = (type shl 4) or flags
                val expected =
                    when {
                        type == 0 -> "Refused(ReservedPacketType(0))"
                        type == 15 && !v5 -> "Refused(ReservedPacketType(15))"
                        flagsAllowed(type, flags) -> frame(name, flags, 0, 2)
                        else -> "Refused(InvalidFlags($name, $flags))"
                    }
                row(clause(flagStatement(type), "type $type ($name) flags $flags"), packet(byteHex(first) + "00"), expected)
            }
        }

    private fun flagsAllowed(
        type: Int,
        flags: Int,
    ): Boolean =
        when (type) {
            3 -> (flags ushr 1) and 3 != 3 && !((flags ushr 1) and 3 == 0 && flags and 8 != 0)
            6, 8, 10 -> flags == 2
            else -> flags == 0
        }

    private fun typeName(type: Int): String =
        when (type) {
            0 -> "Reserved"
            1 -> "Connect"
            2 -> "ConnAck"
            3 -> "Publish"
            4 -> "PubAck"
            5 -> "PubRec"
            6 -> "PubRel"
            7 -> "PubComp"
            8 -> "Subscribe"
            9 -> "SubAck"
            10 -> "Unsubscribe"
            11 -> "UnsubAck"
            12 -> "PingReq"
            13 -> "PingResp"
            14 -> "Disconnect"
            else -> if (v5) "Auth" else "Reserved"
        }

    private fun byteHex(value: Int) = "0123456789abcdef"[value ushr 4].toString() + "0123456789abcdef"[value and 0xF]

    // The rows that run under the receiver's packet-size limit; the rest run without one.
    private val limited = HashSet<CaseId>()

    private fun lengthRow(
        rule: String,
        hex: String,
        vararg lines: String,
    ) = row(clause("§2.2.3", rule), packet(hex), *lines)

    private fun limitedRow(
        rule: String,
        hex: String,
        vararg lines: String,
    ) = lengthRow(rule, hex, *lines).also { limited += it.id }

    // A PUBLISH at QoS 0: framing reads no body, so zeroes stand for it.
    private fun publishOf(body: Int): String = "30" + remainingLength(body) + repeatHex(0, body)

    private fun publishHeaderOf(body: Int): String = "30" + remainingLength(body)

    private val lengthRows: List<Case<Events>> =
        listOf(
            lengthRow("0 is one byte", "c0 00", frame("PingReq", 0, 0, 2)),
            lengthRow("127 is one byte, the largest", publishOf(127), frame("Publish", 0, 127, 2)),
            lengthRow("128 needs a second byte (80 01)", publishOf(128), frame("Publish", 0, 128, 3)),
            lengthRow("16383 is two bytes, the largest (ff 7f)", publishOf(16383), frame("Publish", 0, 16383, 3)),
            lengthRow("16384 needs a third byte (80 80 01)", publishOf(16384), frame("Publish", 0, 16384, 4)),
            lengthRow("2097151 is three bytes, the largest (ff ff 7f)", publishHeaderOf(2097151), "Pending(need=2097155)"),
            lengthRow("2097152 needs a fourth byte (80 80 80 01)", publishHeaderOf(2097152), "Pending(need=2097157)"),
            lengthRow("268435455 is four bytes, the largest (ff ff ff 7f)", "30 ff ff ff 7f", "Pending(need=268435460)"),
            lengthRow(
                "a fifth length byte is refused whatever it holds (80 80 80 80 01)",
                "30 80 80 80 80 01",
                "Refused(InvalidVariableByteInteger(RemainingLength))",
            ),
            lengthRow(
                "a fourth byte that continues is refused at once (ff ff ff ff)",
                "30 ff ff ff ff",
                "Refused(InvalidVariableByteInteger(RemainingLength))",
            ),
            lengthRow(
                "the largest value with a fifth byte is refused (ff ff ff ff 7f)",
                "30 ff ff ff ff 7f",
                "Refused(InvalidVariableByteInteger(RemainingLength))",
            ),
            lengthRow("the first byte alone asks for the length", "30", "Pending(need=2)"),
            lengthRow("a continued first length byte asks for the next", "30 80", "Pending(need=3)"),
            lengthRow("a continued second length byte asks for the next", "30 80 80", "Pending(need=4)"),
            lengthRow("a continued third length byte asks for the fourth", "30 80 80 80", "Pending(need=5)"),
            lengthRow(
                "a longer form than needed is refused (80 00 for 0)",
                "c0 80 00",
                "Refused(InvalidVariableByteInteger(RemainingLength))",
            ),
            lengthRow(
                "a longer form than needed is refused (ff 80 00 for 127)",
                "30 ff 80 00",
                "Refused(InvalidVariableByteInteger(RemainingLength))",
            ),
            lengthRow(
                "a packet whose length is read stops at its end and the next one is framed",
                "c0 00 d0 00",
                frame("PingReq", 0, 0, 2),
                frame("PingResp", 0, 0, 2),
            ),
            limitedRow(
                "the largest packet the receiver allows is awaited whole",
                "30 fc ff 3f",
                "Pending(need=$LIMIT)",
            ),
            limitedRow(
                "a packet one byte over the receiver's limit is refused from its header",
                "30 fd ff 3f",
                "Refused(TooLarge(Publish, ${LIMIT + 1} > $LIMIT))",
            ),
            limitedRow(
                "a packet of the largest size is refused from its header, not awaited",
                "30 ff ff ff 7f",
                "Refused(TooLarge(Publish, 268435460 > $LIMIT))",
            ),
        )

    override val cases: List<Case<Events>> = flagRows + lengthRows

    override fun observe(
        case: Case<Events>,
        steps: List<Step>,
    ): Events {
        val arrivals = Arrivals()
        val lines = ArrayList<String>()
        val limit = if (case.id in limited) LIMIT else Int.MAX_VALUE
        var closed = false
        for (step in steps) {
            if (step !is Step.Peer || closed) continue
            arrivals.add(step.bytes)
            while (!closed && arrivals.unread > 0) {
                WorkMeter.charge(1)
                val view = arrivals.view()
                val generated = generated(view, limit)
                val core = core(view, limit)
                lines.takeIf { generated != core }?.add("generated=$generated core=$core")
                when (generated) {
                    is Peeked.Ready -> {
                        if (generated == core) lines += generated.line
                        arrivals.consume(totalOf(generated.line))
                    }
                    is Peeked.Need -> break
                    is Peeked.Refused -> {
                        if (generated == core) lines += "Refused(${generated.failure})"
                        closed = true
                    }
                }
            }
        }
        if (!closed && arrivals.unread > 0) {
            val view = arrivals.view()
            val need = generated(view, limit)
            if (need is Peeked.Need) lines += "Pending(need=${need.bytes})"
        }
        return Events(lines)
    }

    private fun totalOf(line: String): Int = line.substringAfter("total=").removeSuffix(")").toInt()

    private fun generated(
        view: ReadBuffer,
        limit: Int,
    ): Peeked =
        try {
            val peeked: FramePeek = if (v5) Mqtt5Frames.peek(view, limit) else Mqtt311Frames.peek(view, limit)
            peeked.fold(
                { h ->
                    val type = if (v5) Mqtt5Frames.message(h.typeNibble) else Mqtt311Frames.message(h.typeNibble)
                    Peeked.Ready(frame(type.name, h.flags, h.remainingLength, h.headerBytes))
                },
                { Peeked.Need(it) },
            )
        } catch (refused: MqttDecodeException) {
            Peeked.Refused(refused.failure.toString())
        }

    private fun core(
        view: ReadBuffer,
        limit: Int,
    ): Peeked =
        try {
            MqttFrames.peek(view, version, limit).fold(
                { h -> Peeked.Ready(frame(h.type.name, h.flags, h.remainingLength, h.headerBytes)) },
                { Peeked.Need(it) },
            )
        } catch (refused: MqttDecodeException) {
            Peeked.Refused(refused.failure.toString())
        }

    private companion object {
        const val LIMIT = 1_048_576
    }
}

internal class Mqtt311FramingTable : FramingTable(ProtocolVersion.V311)

internal class Mqtt5FramingTable : FramingTable(ProtocolVersion.V5)
