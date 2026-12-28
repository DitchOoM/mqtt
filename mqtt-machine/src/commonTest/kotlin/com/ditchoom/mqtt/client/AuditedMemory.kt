package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer

/**
 * A factory that keeps the books of every buffer it makes: how many, how big, and which are still out (not freed). A test
 * injects it as a transport's memory to show that a protocol makes everything it owns in that memory and gives it back.
 * Hand it to the transport through `strictNoManagedCopies()` to also fail at the first managed-to-native copy.
 */
class AuditedMemory(
    private val inner: BufferFactory,
) : BufferFactory by inner {
    private val sizes = ArrayList<Int>()
    private val outstanding = ArrayList<Audited>()

    /** How often a buffer was given back that was not out any more. */
    var freedTwice = 0
        private set

    /** Buffers made so far. */
    val made: Int get() = sizes.size

    /** How many buffers of exactly [size] bytes are still out. */
    fun live(size: Int): Int = outstanding.count { it.size == size }

    fun describe(): String = outstanding.map { it.size }.toString()

    /** How many buffers are still out. */
    val live: Int get() = outstanding.size

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val made = Audited(inner.allocate(size, byteOrder), size.inWholeBytes.toInt())
        sizes += made.size
        outstanding += made
        return made
    }

    private inner class Audited(
        private val buffer: PlatformBuffer,
        val size: Int,
    ) : PlatformBuffer by buffer {
        override fun freeNativeMemory() {
            if (!outstanding.remove(this)) freedTwice++
            buffer.freeNativeMemory()
        }
    }
}
