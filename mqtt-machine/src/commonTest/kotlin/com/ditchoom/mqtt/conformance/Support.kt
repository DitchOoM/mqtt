package com.ditchoom.mqtt.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.script

/** What a run of a table's row ended as, in order: one readable line per thing that happened. Equal lines, equal outcome. */
internal data class Events(
    val lines: List<String>,
) {
    constructor(vararg lines: String) : this(lines.toList())

    override fun toString(): String = lines.joinToString(" | ", "[", "]")
}

/** The bytes of [text], hex pairs separated by any spaces: a packet as the spec's own examples write it. */
internal fun wire(text: String): ReadBuffer {
    val clean = text.filter { !it.isWhitespace() }
    require(clean.length % 2 == 0) { "odd number of hex digits in $text" }
    val out = BufferFactory.Default.allocate((clean.length / 2).coerceAtLeast(1).bytes)
    for (i in 0 until clean.length / 2) out.writeByte(clean.substring(2 * i, 2 * i + 2).toInt(16).toByte())
    out.resetForRead()
    return out
}

/** The bytes of a packet as a script: one peer step. */
internal fun packet(text: String) = script { peer(wire(text)) }

/** A MQTT body length as one to four remaining-length bytes, the spec's algorithm (v3.1.1 section 2.2.3). */
internal fun remainingLength(value: Int): String {
    var v = value
    val sb = StringBuilder()
    do {
        var b = v and 0x7F
        v = v ushr 7
        if (v > 0) b = b or 0x80
        sb.append("0123456789abcdef"[b ushr 4]).append("0123456789abcdef"[b and 0xF])
    } while (v > 0)
    return sb.toString()
}

/** [count] bytes of [value], as hex. */
internal fun repeatHex(
    value: Int,
    count: Int,
): String {
    val pair = "0123456789abcdef"[value ushr 4].toString() + "0123456789abcdef"[value and 0xF]
    return pair.repeat(count)
}

/** The peer bytes of the steps joined, in order, however the run cut them (the stream the machine under test sees). */
internal fun peerPieces(steps: List<Step>): List<ReadBuffer> = steps.filterIsInstance<Step.Peer>().map { it.bytes }

internal fun ReadBuffer.hexAt(
    from: Int,
    to: Int,
): String {
    val sb = StringBuilder()
    for (i in from until to) {
        val v = get(i).toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xF])
    }
    return sb.toString()
}

/** A row whose id is [id]: a script and the outcome lines the table must observe. */
internal fun row(
    id: CaseId,
    script: com.ditchoom.sansio.testkit.conformance.Script,
    vararg lines: String,
) = Case(id, script, Events(lines.toList()))

/** A failure of a decoder is typed: the one thing a decoder may throw for bad bytes. */
internal inline fun <R> refusing(
    onRefusal: (MqttDecodeException) -> R,
    block: () -> R,
): R =
    try {
        block()
    } catch (refused: MqttDecodeException) {
        onRefusal(refused)
    }

/**
 * A received byte stream as a decoder sees it: the bytes of every arrival kept until a whole frame is there, the way a
 * link holds what a machine left unread. [frames] is called with the buffer positioned at the next frame's first byte
 * whenever one may be whole; it answers how many bytes it used, or 0 when it needs more, and it may throw a typed refusal.
 */
internal class Arrivals {
    private var held = ByteArray(64)
    private var size = 0
    private var from = 0

    val unread: Int get() = size - from

    fun add(piece: ReadBuffer) {
        val n = piece.remaining()
        if (size + n > held.size) held = held.copyOf(maxOf(held.size * 2, size + n))
        val start = piece.position()
        for (i in 0 until n) held[size + i] = piece.get(start + i)
        size += n
    }

    /** The unread bytes as a buffer positioned at their first byte. */
    fun view(): ReadBuffer {
        val out = BufferFactory.Default.allocate(unread.coerceAtLeast(1).bytes)
        out.writeBytes(held, from, unread)
        out.resetForRead()
        return out
    }

    fun consume(bytes: Int) {
        from += bytes
        if (from == size) {
            from = 0
            size = 0
        }
    }
}
