@file:OptIn(InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.connection.HeadedBody
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The bytes of one queued message, owned by the client's queue, not by the caller: a caller that was cancelled, or whose
 * publish returned, may reuse or free its own buffer at once. One per pooled publish, made in the transport's memory and kept
 * for the op's next message (so the steady state allocates nothing), given back past [RETAIN] bytes and when the client ends.
 *
 * A message gets its bytes by [copyOf] (the caller's buffer, read once) or by [writer] (the caller writes straight into the
 * queue's memory, no second copy), then [written]. With room kept before them, a store gets the whole packet in this memory too ([packet]).
 */
internal class OwnedBytes(
    private val memory: BufferFactory,
) {
    private sealed interface Held {
        object Nothing : Held

        class Buffer(
            val buffer: PlatformBuffer,
        ) : Held
    }

    @kotlin.concurrent.Volatile private var held: Held = Held.Nothing

    // Where the message's bytes are in the buffer: after the room its packet's header needs, when a store will want the packet.
    @kotlin.concurrent.Volatile private var start = 0
    private var end = 0

    private sealed interface Lent {
        object Never : Lent

        /** How a packet given to a store comes back, made once. */
        class Through(
            val release: RunRelease,
        ) : Lent
    }

    private var lent: Lent = Lent.Never

    // Readers of the bytes from other threads (the outgoing list's views, a store): while one reads, the memory is neither given back
    // nor used for the next message.
    private val readers = AtomicInt(0)
    private val retired = AtomicReference<List<PlatformBuffer>>(emptyList())

    /** A reader starts looking at the bytes: they are not given back until [unpin]. Any thread. */
    fun pin() {
        readers.incrementAndFetch()
    }

    /** The reader is done; memory that was due to be given back meanwhile goes back now. Any thread. */
    fun unpin() {
        if (readers.decrementAndFetch() == 0) for (b in retired.exchange(emptyList())) b.freeNativeMemory()
    }

    /**
     * The first [length] bytes, copied into managed memory the caller may keep: read from where the message was written, by absolute
     * index, so a lane that moves the buffer's position meanwhile changes nothing. Only between [pin] and [unpin]; whether the
     * message is still the one asked for is the caller's to check afterwards.
     */
    fun copyOut(length: Int): ReadBuffer {
        val from = (held as? Held.Buffer)?.buffer ?: return ReadBuffer.EMPTY_BUFFER
        val at = start
        val n = minOf(length, from.capacity - at)
        val out = BufferFactory.managed().allocate(n.bytes)
        for (i in 0 until n) out[i] = from[at + i]
        out.position(n)
        out.resetForRead()
        return out
    }

    /**
     * [source] from its position to its limit, copied behind [before] free bytes; [source] is not moved. The view is valid until the
     * next use or [free].
     */
    fun copyOf(
        source: ReadBuffer,
        before: Int,
    ): ReadBuffer {
        val out = writer(source.remaining(), before)
        val at = source.position()
        out.write(source)
        source.position(at)
        return written()
    }

    /** Room for [capacity] bytes to be written, behind [before] free bytes; [written] answers what was written. */
    fun writer(
        capacity: Int,
        before: Int,
    ): WriteBuffer {
        val buffer = room(before + capacity)
        buffer.resetForWrite()
        buffer.position(before)
        start = before
        return buffer
    }

    /** What a [writer] holds now, readable from its start. */
    fun written(): ReadBuffer {
        val buffer = (held as Held.Buffer).buffer
        buffer.resetForRead()
        end = buffer.limit()
        buffer.position(start)
        return buffer
    }

    /** Whether the header of [body]'s packet fits before the message. */
    fun hasRoomBefore(body: HeadedBody): Boolean = start >= body.emptySize + LENGTH_GROWTH

    /**
     * The whole PUBLISH of [body] as [delivery], in this memory: its header is written right before the message, and nothing is copied.
     * Whoever gets it closes it; until then the view of the message is not to be read ([packetClosed]).
     */
    fun packet(
        body: HeadedBody,
        delivery: Delivery,
    ): ByteSegments {
        val buffer = (held as Held.Buffer).buffer
        // Written as if it were empty, ending where the message begins; then the fixed header again, with the length it has.
        val empty = start - body.emptySize
        buffer.setLimit(buffer.capacity)
        buffer.position(empty)
        body.writeEmpty(buffer, delivery)
        val flags = buffer[empty]
        var at = empty + 1
        while (buffer[at++] < 0) Unit
        var length = end - at
        var digits = 1
        while (length ushr (7 * digits) != 0) digits++
        val first = at - digits - 1
        buffer[first] = flags
        for (i in 1..digits) {
            val more = if (i < digits) 0x80 else 0
            buffer[first + i] = ((length and 0x7F) or more).toByte()
            length = length ushr 7
        }
        buffer.position(first)
        buffer.setLimit(end)
        pin()
        return byteSegmentsOfRun(buffer, release())
    }

    /** The packet given by [packet] is closed: the message can be read again as [written] gave it. */
    fun packetClosed() {
        val h = held
        if (h !is Held.Buffer) return
        h.buffer.position(0)
        h.buffer.setLimit(end)
        h.buffer.position(start)
    }

    private fun release(): RunRelease =
        when (val l = lent) {
            is Lent.Through -> l.release
            Lent.Never -> RunRelease { unpin() }.also { lent = Lent.Through(it) }
        }

    /** The message is over: keeps the bytes for the next one unless they are large. */
    fun trim() {
        val h = held
        if (h is Held.Buffer && h.buffer.capacity > RETAIN) free()
    }

    /** Gives the memory back. */
    fun free() {
        val h = held
        held = Held.Nothing
        if (h !is Held.Buffer) return
        if (readers.load() == 0) {
            h.buffer.freeNativeMemory()
            return
        }
        // A reader may be looking at it: the last one to leave gives it back.
        while (true) {
            val now = retired.load()
            if (retired.compareAndSet(now, now + h.buffer)) break
        }
        // The reader may have left between the check and the hand-over: nobody would free it then.
        if (readers.load() == 0) for (b in retired.exchange(emptyList())) b.freeNativeMemory()
    }

    private fun room(size: Int): PlatformBuffer {
        val h = held
        if (h is Held.Buffer && h.buffer.capacity >= size && readers.load() == 0) return h.buffer
        free()
        val made = memory.allocate(maxOf(size, MINIMUM).bytes)
        held = Held.Buffer(made)
        return made
    }

    companion object {
        /** How much longer the length of a packet may be written than that of the same packet without its payload. */
        const val LENGTH_GROWTH = 3
        private const val MINIMUM = 256
        private const val RETAIN = 64 * 1024
    }
}
