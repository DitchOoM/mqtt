@file:OptIn(com.ditchoom.mqtt.MqttCodecInternals::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.DecodeFailure
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttFrames
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.ConnectRefused
import com.ditchoom.mqtt.client.ConnectRefusedForNow
import com.ditchoom.mqtt.client.MalformedPacket
import com.ditchoom.mqtt.client.PublishRefused
import com.ditchoom.mqtt.client.ReceiveMaximumExceeded
import com.ditchoom.mqtt.client.SessionDiscarded
import com.ditchoom.mqtt.client.SubscribeRefused
import com.ditchoom.mqtt.client.UnexpectedPacket
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.ContractSuite
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.Failures
import kotlin.time.Duration.Companion.seconds

/**
 * The sans-io contract's executable spec, run on each MQTT machine: a transcript of CONNACK, a QoS 0, a QoS 1 and a QoS 2
 * PUBLISH, a PUBREL and a PINGRESP fed at every split, under every room, finished and lost at every offset. Handlers
 * settle at once, so the transcript's acknowledgements are part of the output.
 */
abstract class MqttContractSuite<C : Any> internal constructor(
    private val proto: Proto<C>,
) : ContractSuite() {
    private val frames: List<ReadBuffer> =
        listOf(
            proto.connAck(SessionPresent.Absent, 0xFFFF),
            proto.publish(Delivery.AtMostOnce, "a/b", "zero"),
            proto.publish(Delivery.atLeastOnce(PacketId.of(1)), "a/b", "one"),
            proto.publish(Delivery.exactlyOnce(PacketId.of(2)), "a/b", "two"),
            proto.ack(PacketType.PubRel, 2, 0),
            proto.pingResp(),
        )

    override val transcript: ReadBuffer
        get() = bytes { out -> frames.forEach { out.write(it.slice()) } }

    override val frameEnds: IntArray
        get() {
            var at = 0
            return IntArray(frames.size) { i ->
                at += frames[i].remaining()
                at
            }
        }

    /** Every failure leaf the client produces: MQTT's rejections, unavailabilities and the violations that end a link. */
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
        get() = bytes { out -> MqttFrames.writeHeader(out, 0x30, LIMIT * 2) }

    override fun machine(log: EventLog): Machine {
        lateinit var machines: MqttMachines<C>
        val inbound =
            object : Inbound {
                override fun atMostOnce(
                    kept: ByteSegments,
                    topic: InboundTopic,
                    carries: CarriedIds,
                ) {
                    log.event("q0 ${kept.onlyRun().hex()}")
                    kept.close()
                }

                override fun ordered(
                    seq: Seq,
                    kept: ByteSegments,
                    topic: InboundTopic,
                    carries: CarriedIds,
                ) {
                    log.event("q ${kept.onlyRun().hex()}")
                    kept.close()
                    machines.settle(seq, Settlement.Done)
                }

                override fun connected(resumed: Boolean) = Unit

                override fun linkEnded() = Unit
            }
        val limits = Limits.Default.withMaxMessageBytes(LIMIT.bytes)
        machines = MqttMachines(proto.wire(0, SessionStart.Clean, 16), limits, inbound, 15.seconds, memory = BufferFactory.Default)
        val session = Session(machines, limits, Reconnect.Never)
        val driven = session.driven
        driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
        return object : Machine {
            override fun onBytes(
                input: Inlet,
                mark: Mark,
                now: Nanos,
            ): Want = driven.onBytes(input, mark, now)

            override fun onFlush(
                out: Outlet,
                now: Nanos,
            ): Next = driven.onFlush(out, now)

            override fun onEnd(
                end: Failure,
                now: Nanos,
            ) {
                driven.onEnd(end, now)
                log.ended(machines.seen(end))
            }
        }
    }

    private companion object {
        const val LIMIT = 1024
    }
}

class Mqtt311ContractTest : MqttContractSuite<Unit>(V311)

class Mqtt5ContractTest : MqttContractSuite<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
