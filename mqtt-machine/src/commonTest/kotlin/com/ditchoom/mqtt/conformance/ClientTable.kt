package com.ditchoom.mqtt.conformance

import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.machine.Proto
import com.ditchoom.mqtt.machine.Rig
import com.ditchoom.mqtt.machine.V311
import com.ditchoom.mqtt.machine.V5
import com.ditchoom.mqtt.machine.hex
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter
import com.ditchoom.sansio.testkit.conformance.script

/**
 * The client as a receiver of the server's bytes: what it must accept after CONNACK, what it must refuse and close over,
 * and what it writes back, driven by a server's byte stream cut anywhere. A row's lines are `delivered(topic)` for each
 * QoS 0 delivery, `wrote(hex)` for what the client sent in reply, and `ended(Failure)` when the link was closed.
 */
internal abstract class ClientTable<C : Any>(
    private val proto: Proto<C>,
    private val spec: String,
    name: String,
) : ConformanceTable<Events>(name) {
    override val workBudget get() = WorkBudget(base = 20_000, perByte = 4_000)

    private fun server(vararg packets: com.ditchoom.buffer.ReadBuffer) =
        script {
            for (p in packets) peer(p)
        }

    protected fun clause(
        statement: String,
        rule: String,
        vararg packets: com.ditchoom.buffer.ReadBuffer,
        lines: List<String>,
    ) = Case(OasisClause(spec, statement, rule), server(*packets), Events(lines))

    protected fun hexOf(p: com.ditchoom.buffer.ReadBuffer) = p.hex()

    protected val connAck get() = proto.connAck(SessionPresent.Absent, 0xFFFF)

    protected fun probe(
        statement: String,
        rule: String,
        vararg packets: com.ditchoom.buffer.ReadBuffer,
    ) = clause(statement, rule, *packets, lines = listOf("?"))

    private fun pub(
        delivery: Delivery,
        payload: String = "x",
    ) = proto.publish(delivery, "a/b", payload)

    private fun ack(
        type: PacketType,
        id: Int,
    ) = proto.ack(type, id, 0)

    /** What the client writes to end the connection over a violation: nothing on 3.1.1, a DISCONNECT with its reason on 5.0. */
    protected abstract fun closing(): String

    protected fun common(
        qos1: String,
        qos2: String,
    ): List<Case<Events>> =
        listOf(
            clause(
                "MQTT-3.3.4-1",
                "a QoS 0 PUBLISH after CONNACK is delivered",
                connAck,
                pub(Delivery.AtMostOnce),
                lines = listOf("delivered(${pub(Delivery.AtMostOnce).hex()})"),
            ),
            clause(
                "MQTT-4.8.0-1",
                "a PUBLISH before CONNACK closes the link",
                pub(Delivery.AtMostOnce),
                lines = listOf("wrote(${closing()})", "ended(UnexpectedPacket)"),
            ),
            clause(
                "§3.2.0",
                "a PINGRESP before CONNACK is not acted on (the rule binds the server)",
                proto.pingResp(),
                lines = emptyList(),
            ),
            clause(
                "§3.2.2",
                "a refusing CONNACK ends the link as refused",
                proto.refusedConnAck(),
                lines = listOf("ended(ConnectRefused)"),
            ),
            clause(
                "MQTT-4.8.0-1",
                "a second CONNACK closes the link",
                connAck,
                connAck,
                lines = listOf("wrote(${closing()})", "ended(UnexpectedPacket)"),
            ),
            clause("§3.13", "a PINGRESP after CONNACK is accepted", connAck, proto.pingResp(), lines = emptyList()),
            clause(
                "§3.13",
                "an unsolicited PINGRESP twice is accepted",
                connAck,
                proto.pingResp(),
                proto.pingResp(),
                lines = emptyList(),
            ),
            clause(
                "MQTT-4.8.0-1",
                "a PINGREQ from the server closes the link",
                connAck,
                proto.pingReq(),
                lines = listOf("wrote(${closing()})", "ended(UnexpectedPacket)"),
            ),
            clause(
                qos1,
                "a QoS 1 PUBLISH is delivered and acknowledged with PUBACK of its id",
                connAck,
                pub(Delivery.atLeastOnce(PacketId.of(1))),
                lines = listOf("ordered(${pub(Delivery.atLeastOnce(PacketId.of(1))).hex()})", "wrote(${ack(PacketType.PubAck, 1).hex()})"),
            ),
            clause(
                qos2,
                "a QoS 2 PUBLISH is delivered and acknowledged with PUBREC of its id",
                connAck,
                pub(Delivery.exactlyOnce(PacketId.of(2))),
                lines = listOf("ordered(${pub(Delivery.exactlyOnce(PacketId.of(2))).hex()})", "wrote(${ack(PacketType.PubRec, 2).hex()})"),
            ),
            clause(
                "§4.3.3",
                "a PUBREL for a PUBLISH not held is answered with PUBCOMP",
                connAck,
                ack(PacketType.PubRel, 7),
                lines = listOf("wrote(${ack(PacketType.PubComp, 7).hex()})"),
            ),
            clause(
                "§4.3.3",
                "a duplicate QoS 2 PUBLISH while the first is unsettled is delivered once, acknowledged once",
                connAck,
                pub(Delivery.exactlyOnce(PacketId.of(2))),
                pub(Delivery.exactlyOnce(PacketId.of(2))),
                lines = listOf("ordered(${pub(Delivery.exactlyOnce(PacketId.of(2))).hex()})", "wrote(${ack(PacketType.PubRec, 2).hex()})"),
            ),
            clause(
                "§4.3.2",
                "an acknowledgement for a PUBLISH never sent is ignored",
                connAck,
                ack(PacketType.PubAck, 7),
                lines = emptyList(),
            ),
            clause("§4.3.3", "a PUBREC for a PUBLISH never sent is ignored", connAck, ack(PacketType.PubRec, 7), lines = emptyList()),
            clause(
                "§4.3.3",
                "a PUBCOMP for a PUBLISH never sent is ignored",
                connAck,
                ack(PacketType.PubComp, 7),
                lines = emptyList(),
            ),
            clause(
                "§3.9",
                "a SUBACK for a SUBSCRIBE never sent is ignored",
                connAck,
                proto.subAck(3, com.ditchoom.mqtt.core.QoS.AtLeastOnce),
                lines = emptyList(),
            ),
            clause(
                "§3.11",
                "an UNSUBACK for an UNSUBSCRIBE never sent is ignored",
                connAck,
                proto.unsubAck(3),
                lines = emptyList(),
            ),
        )

    protected abstract fun rows(): List<Case<Events>>

    override val cases: List<Case<Events>> by lazy { rows() }

    override fun observe(
        case: Case<Events>,
        steps: List<Step>,
    ): Events {
        val r = Rig(proto)
        r.open()
        val link = r.link
        for (step in steps) {
            WorkMeter.charge(1)
            when (step) {
                is Step.Peer -> link.feed(step.bytes)
                is Step.Advance -> link.advance(step.by.inWholeNanoseconds)
                Step.PeerFinishes -> link.finish()
                else -> link.lose()
            }
        }
        val lines = ArrayList<String>()
        for (kept in r.inbound.atMostOnce) lines += "delivered($kept)"
        // An ordered delivery waits for its handler: settle each, in arrival order, and the acknowledgement is written.
        for ((seq, kept) in r.inbound.ordered.toList()) {
            lines += "ordered($kept)"
            if (!link.isEnded) r.settle(seq)
        }
        val wrote = r.written()
        if (wrote.isNotEmpty()) lines += "wrote($wrote)"
        if (link.isEnded) lines += "ended(${r.machines.verdict(End.WeReset(EndCode.None))::class.simpleName})"
        return Events(lines)
    }
}

internal class Mqtt311ClientTable : ClientTable<Unit>(V311, MQTT_311, "mqtt311-client") {
    override fun closing() = "e000"

    override fun rows() = common("MQTT-4.3.2-2", "MQTT-4.3.3-2")
}

internal class Mqtt5ClientTable : ClientTable<com.ditchoom.mqtt.v5.DisconnectReason>(V5, MQTT_5, "mqtt5-client") {
    override fun closing() = "e00182"

    override fun rows() = common("MQTT-4.3.2-4", "MQTT-4.3.3-8")
}
