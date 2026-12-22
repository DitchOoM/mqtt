package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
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
 * queue's memory, no second copy), then [written].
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

    // Readers of the bytes from other threads (the outgoing list's views): memory is given back only while none reads.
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
        val n = minOf(length, from.capacity)
        val out = BufferFactory.managed().allocate(n.bytes)
        for (i in 0 until n) out[i] = from[i]
        out.position(n)
        out.resetForRead()
        return out
    }

    /** [source] from its position to its limit, copied; [source] is not moved. The view is valid until the next use or [free]. */
    fun copyOf(source: ReadBuffer): ReadBuffer {
        val buffer = room(source.remaining())
        buffer.resetForWrite()
        val at = source.position()
        buffer.write(source)
        source.position(at)
        buffer.resetForRead()
        return buffer
    }

    /** Room for [capacity] bytes to be written, from the start; [written] answers what was written. */
    fun writer(capacity: Int): WriteBuffer {
        val buffer = room(capacity)
        buffer.resetForWrite()
        return buffer
    }

    /** What a [writer] holds now, readable from its start. */
    fun written(): ReadBuffer {
        val buffer = (held as Held.Buffer).buffer
        buffer.resetForRead()
        return buffer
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
        if (h is Held.Buffer && h.buffer.capacity >= size) return h.buffer
        free()
        val made = memory.allocate(maxOf(size, MINIMUM).bytes)
        held = Held.Buffer(made)
        return made
    }

    private companion object {
        const val MINIMUM = 256
        const val RETAIN = 64 * 1024
    }
}
