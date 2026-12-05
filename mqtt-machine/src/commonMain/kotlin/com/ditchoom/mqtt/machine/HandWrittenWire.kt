package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.FixedHeader
import com.ditchoom.mqtt.core.FramePeek
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Truncation
import com.ditchoom.sansio.FrameKind

/**
 * Framing over mqtt-core's hand-written [MqttFrames]: the half of the seam both versions share. Remembers the last
 * peeked header for the decodes that follow it (the machine is confined to its lane, and so is its wire).
 */
internal abstract class HandWrittenWire<C>(
    final override val version: ProtocolVersion,
) : Wire<C> {
    // A value class cannot be lateinit; before the first peek this answers "need 2 bytes", which no decode reads.
    private var last: FramePeek = MqttFrames.peekHeader(ReadBuffer.EMPTY_BUFFER, version, 0)

    /** The header the last [peek] found whole. */
    protected val header: FixedHeader
        get() = last.fold({ it }, { throw IllegalStateException("decode before a whole packet was peeked") })

    final override fun peek(
        input: ReadBuffer,
        maxBytes: Int,
    ): WirePeek =
        MqttFrames.peek(input, version, maxBytes).let { peeked ->
            peeked.fold(
                ready = {
                    last = peeked
                    WirePeek.ready(it.type, it.totalBytes)
                },
                needAtLeast = { WirePeek.needAtLeast(it) },
            )
        }

    final override fun truncatedKind(input: ReadBuffer): FrameKind =
        when (val t = MqttFrames.truncation(input, version)) {
            is Truncation.InPacket -> FrameKind(t.type.nibble)
            is Truncation.InFixedHeader -> FrameKind(0)
        }
}
