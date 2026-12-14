package com.ditchoom.mqtt.conformance

import com.ditchoom.buffer.codec.wire.FixedHeader
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.wire.Mqtt311Frames
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/**
 * Whole packets through the generated framing and decoders, split at every byte: each row is one packet (or a stream of
 * them) and the line the decoder ends with, `Ok(Type)` for a packet it read in full, with every accessor called, or
 * `Refused(failure)` for the typed refusal. After a refusal nothing more is read, as a client closes the connection.
 */
internal abstract class DecodeTable(
    private val v5: Boolean,
    name: String,
) : ConformanceTable<Events>(name) {
    override val workBudget get() = WorkBudget(base = 64, perByte = 24)

    protected val spec = if (v5) MQTT_5 else MQTT_311

    protected fun ok(
        statement: String,
        variant: String,
        hex: String,
        vararg types: String,
    ) = row(OasisClause(spec, statement, variant), packet(hex), *types.map { "Ok($it)" }.toTypedArray())

    protected fun refused(
        statement: String,
        variant: String,
        hex: String,
        failure: String,
    ) = row(OasisClause(spec, statement, variant), packet(hex), "Refused($failure)")

    override fun observe(
        case: Case<Events>,
        steps: List<Step>,
    ): Events {
        val arrivals = Arrivals()
        val lines = ArrayList<String>()
        var closed = false
        for (step in steps) {
            if (step !is Step.Peer || closed) continue
            arrivals.add(step.bytes)
            while (!closed && arrivals.unread > 0) {
                WorkMeter.charge(1)
                val view = arrivals.view()
                try {
                    val peeked = if (v5) Mqtt5Frames.peek(view, Int.MAX_VALUE) else Mqtt311Frames.peek(view, Int.MAX_VALUE)
                    var header: FixedHeader? = null
                    peeked.fold({ header = it }, { })
                    val h = header ?: break
                    if (arrivals.unread < h.totalBytes) break
                    val summary = if (v5) Decoded5.summary(view, h) else Decoded311.summary(view, h)
                    lines += "Ok(${summary.substringBefore('(').removePrefix("Mqtt311").removePrefix("Mqtt5")})"
                    arrivals.consume(h.totalBytes)
                } catch (refused: MqttDecodeException) {
                    lines += "Refused(${refused.failure})"
                    closed = true
                }
            }
        }
        return Events(lines)
    }
}
