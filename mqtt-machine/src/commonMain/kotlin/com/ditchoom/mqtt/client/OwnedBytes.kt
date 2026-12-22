package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes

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

    private var held: Held = Held.Nothing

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
        if (h is Held.Buffer) h.buffer.freeNativeMemory()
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
