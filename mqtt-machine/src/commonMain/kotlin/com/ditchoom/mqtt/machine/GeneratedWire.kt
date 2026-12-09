package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.wire.FixedHeader
import com.ditchoom.buffer.codec.wire.FramePeek
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.outcome.FrameKind

/**
 * Framing over a version's generated frames (mqtt-wire): the half of the seam both versions share. Remembers the
 * packet the last peek found whole, header and bytes, for the decodes that follow it (the machine is confined to its
 * lane, and so is its wire).
 */
internal abstract class GeneratedWire<C>(
    final override val version: ProtocolVersion,
) : Wire<C> {
    // A value class cannot be lateinit; before the first peek this answers "need 2 bytes", which no decode reads.
    private var last: FramePeek = FramePeek.needAtLeast(2)
    private var lastInput: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** The header the last [peek] found whole. */
    protected val header: FixedHeader
        get() = last.fold({ it }, { throw IllegalStateException("decode before a whole packet was peeked") })

    /** The bytes the last [peek] found a whole packet at, for the decodes the machine asks without them. */
    protected val packet: ReadBuffer get() = lastInput

    /** The version's generated `peek`: the whole next frame, or the bytes it needs. */
    protected abstract fun frame(
        input: ReadBuffer,
        maxBytes: Int,
    ): FramePeek

    /** The version's generated `peekHeader`: the next frame's header once it is whole. */
    protected abstract fun frameHeader(input: ReadBuffer): FramePeek

    /** The version's generated `message`: the packet type of a nibble its peek accepted. */
    protected abstract fun message(nibble: Int): PacketType

    final override fun peek(
        input: ReadBuffer,
        maxBytes: Int,
    ): WirePeek =
        frame(input, maxBytes).let { peeked ->
            peeked.fold(
                {
                    last = peeked
                    lastInput = input
                    WirePeek.ready(message(it.typeNibble), it.totalBytes)
                },
                { WirePeek.needAtLeast(it) },
            )
        }

    final override fun truncatedKind(input: ReadBuffer): FrameKind {
        val peeked =
            try {
                frameHeader(input)
            } catch (malformed: MqttDecodeException) {
                return FrameKind(0)
            }
        return peeked.fold({ FrameKind(it.typeNibble) }, { FrameKind(0) })
    }
}
