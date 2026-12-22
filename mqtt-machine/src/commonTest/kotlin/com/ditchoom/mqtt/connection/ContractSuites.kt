@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.testkit.contract.ClientContract
import com.ditchoom.mqtt.testkit.contract.ClientEngineFactory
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
import kotlin.time.Duration.Companion.seconds

/** What the adapter's handler does with each inbound message: the faithful engine, and one deliberate defect each. */
internal enum class Handler {
    /** Reports the message, closes it, settles its place at once. */
    Faithful,

    /** Never finishes a place: nothing is acknowledged. */
    NeverSettles,

    /** Never closes what it kept. */
    LeaksKept,

    /** Does not tell the log what it received. */
    ReportsNothing,
}

/** The existing machine of [proto], as the client contract's factory builds it. */
internal fun <C : Any> existingClient(
    proto: Proto<C>,
    handler: Handler = Handler.Faithful,
): ClientEngineFactory =
    ClientEngineFactory { log, maxMessageBytes ->
        lateinit var machines: MqttMachines<C>
        val inbound =
            object : Inbound {
                override fun atMostOnce(
                    kept: ByteSegments,
                    topic: InboundTopic,
                    carries: CarriedIds,
                ) {
                    if (handler != Handler.ReportsNothing) log.event("q0 ${kept.onlyRun().hex()}")
                    if (handler != Handler.LeaksKept) kept.close()
                }

                override fun ordered(
                    seq: Seq,
                    kept: ByteSegments,
                    topic: InboundTopic,
                    carries: CarriedIds,
                    from: From,
                ): Reception {
                    if (handler != Handler.ReportsNothing) log.event("q ${kept.onlyRun().hex()}")
                    if (handler != Handler.LeaksKept) kept.close()
                    if (handler != Handler.NeverSettles) machines.places.settle(seq, Settlement.Done)
                    return Reception.Taken
                }

                override fun connected(resumed: Boolean) = Unit

                override fun linkEnded() = Unit
            }
        val limits = Limits.Default.withMaxMessageBytes(maxMessageBytes.bytes)
        machines =
            MqttMachines(proto.wire(0, SessionStart.Clean, 16), limits, inbound, 15.seconds, 5.seconds, memory = BufferFactory.Default)
        val driven = Session(machines, limits, Reconnect.Never).driven
        driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
        object : Machine {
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

class Mqtt311ContractTest : ClientContract(ProtocolVersion.V311, existingClient(V311))

class Mqtt5ContractTest : ClientContract(ProtocolVersion.V5, existingClient(V5))
