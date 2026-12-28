package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.Retain
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch

/** One of our PUBLISHes as a store gave it back: [packet] is the whole packet, written again as it is but for DUP and what is left of its expiry. */
internal class StoredPublish(
    val packet: PlatformBuffer,
    view: InboundView,
    override val topicAlias: Int,
    private val expiry: ExpiryAt,
) : PublishBody {
    /** Where the Message Expiry Interval is in the packet. */
    sealed interface ExpiryAt {
        object Nowhere : ExpiryAt

        class Byte(
            val at: Int,
            val seconds: Long,
        ) : ExpiryAt
    }

    override val size: Int = packet.limit()
    override val payloadBytes: Int = size - view.payloadOffset
    override val retain: Retain = if (view.flags and 1 != 0) Retain.Retained else Retain.NotRetained
    override val lifetime: Lifetime =
        when (expiry) {
            ExpiryAt.Nowhere -> Lifetime.Forever
            is ExpiryAt.Byte -> Lifetime.seconds(expiry.seconds)
        }

    override fun remaining(seconds: Long) {
        if (expiry is ExpiryAt.Byte) for (i in 0..3) packet[expiry.at + i] = (seconds ushr (24 - 8 * i)).toByte()
    }

    override fun write(
        out: WriteBuffer,
        delivery: Delivery,
    ) {
        val flags = packet[0].toInt() and DUP.inv()
        packet[0] = (if (delivery.duplicate) flags or DUP else flags).toByte()
        packet.position(0)
        out.write(packet)
        packet.position(0)
    }

    // Who reads the packet: the session until the message is over, and whoever looks at the outgoing list meanwhile.
    private val readers = AtomicInt(1)

    /** The message is over, or a reader is done: the last one gives the memory back. */
    fun free() {
        if (readers.decrementAndFetch() == 0) packet.freeNativeMemory()
    }

    /** A copy of the payload in memory the caller may keep, or [gone] when the message is over. Any thread. */
    inline fun <R> payload(
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R {
        while (true) {
            val now = readers.load()
            if (now == 0) return gone()
            if (readers.compareAndSet(now, now + 1)) break
        }
        val copy = BufferFactory.managed().allocate(payloadBytes.bytes)
        try {
            for (i in size - payloadBytes until size) copy.writeByte(packet[i])
        } finally {
            free()
        }
        copy.resetForRead()
        return block(copy)
    }

    private companion object {
        const val DUP = 0b1000
    }
}
