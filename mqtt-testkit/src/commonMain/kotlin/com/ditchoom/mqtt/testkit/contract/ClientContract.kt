@file:OptIn(MqttCodecInternals::class, MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.MqttFrames
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.client.ConnectRefused
import com.ditchoom.mqtt.client.ConnectRefusedForNow
import com.ditchoom.mqtt.client.MalformedPacket
import com.ditchoom.mqtt.client.PublishRefused
import com.ditchoom.mqtt.client.ReceiveMaximumExceeded
import com.ditchoom.mqtt.client.SessionDiscarded
import com.ditchoom.mqtt.client.SubscribeRefused
import com.ditchoom.mqtt.client.UnexpectedPacket
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.testkit.ContractSuite
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.Failures
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Builds the client machine under test: a fresh one for one link, a clean session, no keep-alive, an inbound window of 16.
 * It reports every inbound PUBLISH to [EventLog.event] as `q0 <hex>` (QoS 0) or `q <hex>` (QoS 1 and 2), the hex being the
 * whole packet, and finishes the handler's place at once (QoS 1/2 acknowledgements leave in arrival order). It closes
 * every kept slice. A message over [maxMessageBytes] is refused from its header.
 */
@MqttEngineApi
fun interface ClientEngineFactory {
    fun machine(
        log: EventLog,
        maxMessageBytes: Int,
    ): Machine
}

/**
 * The executable spec of an MQTT client machine of one [version]: the sans-io contract ([ContractSuite]) over a transcript
 * of CONNACK, a QoS 0, a QoS 1 and a QoS 2 PUBLISH, a PUBREL and a PINGRESP, plus what MQTT adds: every PUBLISH reaches the
 * handler once in order, and acknowledgements leave in arrival order (PUBACK, PUBREC, then PUBCOMP after PUBREL).
 */
@MqttEngineApi
abstract class ClientContract(
    private val version: ProtocolVersion,
    private val factory: ClientEngineFactory,
) : ContractSuite() {
    private val server = ServerFrames(version)

    private val frames: List<ReadBuffer>
        get() =
            listOf(
                server.connAck(0xFFFF),
                server.publish(Delivery.AtMostOnce, "a/b", "zero"),
                server.publish(Delivery.atLeastOnce(PacketId.of(1)), "a/b", "one"),
                server.publish(Delivery.exactlyOnce(PacketId.of(2)), "a/b", "two"),
                server.pubRel(2),
                server.pingResp(),
            )

    override val transcript: ReadBuffer
        get() = built { out -> frames.forEach { out.write(it) } }

    override val frameEnds: IntArray
        get() {
            var at = 0
            return frames
                .map {
                    at += it.remaining()
                    at
                }.toIntArray()
        }

    /** Every failure leaf a client produces: MQTT's rejections, unavailabilities and the violations that end a link. */
    override val failures: Failures
        get() =
            Failures.of(
                PublishRefused(ReasonCode.UnspecifiedError),
                SubscribeRefused(ReasonCode.UnspecifiedError),
                ConnectRefused(ReasonCode.NotAuthorized),
                SessionDiscarded,
                ConnectRefusedForNow(ReasonCode.ServerBusy),
                MalformedPacket(DecodeFailure.ReservedPacketType(0)),
                UnexpectedPacket(PacketType.PingReq),
                ReceiveMaximumExceeded(16),
            )

    override val oversizedHeader: ReadBuffer
        get() = built { out -> MqttFrames.writeHeader(out, 0x30, LIMIT * 2) }

    override fun machine(log: EventLog): Machine = factory.machine(log, LIMIT)

    @Test
    fun everyPublishReachesTheHandlerOnceInArrivalOrder() {
        val log = EventLog()
        val h = MachineHarness(machine(log))
        h.room(Int.MAX_VALUE)
        h.feed(transcript, com.ditchoom.sansio.Mark.None)
        val publishes = frames.slice(1..3)
        val expected = listOf("q0 ", "q ", "q ").zip(publishes) { prefix, frame -> prefix + hex(frame) + ";" }.joinToString("")
        assertEquals(expected, log.transcript(), "handler events")
        h.lose()
        h.assertNothingKept()
    }

    @Test
    fun acknowledgementsLeaveInArrivalOrder() {
        val h = MachineHarness(machine(EventLog()))
        h.room(Int.MAX_VALUE)
        h.feed(transcript, com.ditchoom.sansio.Mark.None)
        val written = packets(h.writtenBytes())
        h.lose()
        assertEquals(
            listOf(
                PacketType.Connect to NO_ID,
                PacketType.PubAck to 1,
                PacketType.PubRec to 2,
                PacketType.PubComp to 2,
            ),
            written,
            "what the client wrote: its CONNECT, then PUBACK 1, PUBREC 2 and, once PUBREL 2 arrived, PUBCOMP 2",
        )
    }

    private fun hex(frame: ReadBuffer): String {
        val view = frame.slice()
        val out = StringBuilder()
        while (view.hasRemaining()) {
            val b = view.readByte().toInt() and 0xff
            out.append(DIGITS[b ushr 4]).append(DIGITS[b and 0xf])
        }
        return out.toString()
    }

    /** The packet type of each frame in [out], and its packet id where the type carries one first in the body. */
    private fun packets(out: ReadBuffer): List<Pair<PacketType, Int>> {
        val seen = ArrayList<Pair<PacketType, Int>>()
        while (out.hasRemaining()) {
            val first = out.readByte().toInt() and 0xff
            var length = 0
            var shift = 0
            while (true) {
                val b = out.readByte().toInt() and 0xff
                length += (b and 0x7f) shl shift
                if (b and 0x80 == 0) break
                shift += 7
            }
            val type = PacketType.entries.first { it.nibble == first ushr 4 }
            val end = out.position() + length
            val id =
                when (type) {
                    PacketType.PubAck, PacketType.PubRec, PacketType.PubRel, PacketType.PubComp -> out.readShort().toInt() and 0xffff
                    else -> NO_ID
                }
            out.position(end)
            seen.add(type to id)
        }
        return seen
    }

    private companion object {
        const val LIMIT = 1024
        const val NO_ID = -1
        const val DIGITS = "0123456789abcdef"
    }
}
