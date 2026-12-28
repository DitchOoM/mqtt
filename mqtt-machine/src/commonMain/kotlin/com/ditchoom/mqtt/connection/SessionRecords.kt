@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.store.StoreFailure

/** The record that says that a session exists, whatever else it holds: the format of the session's own records, and the version it speaks. */
internal object SessionRecord {
    /** What this library writes. A session of a higher one is not read. */
    const val FORMAT = 1

    fun encode(
        version: ProtocolVersion,
        memory: BufferFactory,
    ): ByteSegments {
        val out = memory.allocate(2.bytes)
        out.writeByte(FORMAT.toByte())
        out.writeByte(version.level.toByte())
        out.resetForRead()
        return byteSegmentsOfChunk(out)
    }

    fun decode(from: ReadBuffer): Decoded {
        if (from.remaining() < 2) return Decoded.Unreadable(StoreFailure.Damaged("the session's own record"))
        val format = from.readByte().toInt() and 0xFF
        if (format > FORMAT) return Decoded.Unreadable(StoreFailure.NewerFormat(format, FORMAT))
        val level = from.readByte().toInt() and 0xFF
        val version = ProtocolVersion.entries.firstOrNull { it.level == level }
        return if (format < 1 || version == null) {
            Decoded.Unreadable(StoreFailure.Damaged("the session's own record"))
        } else {
            Decoded.Of(version)
        }
    }

    sealed interface Decoded {
        class Of(
            val version: ProtocolVersion,
        ) : Decoded

        class Unreadable(
            val why: StoreFailure,
        ) : Decoded
    }
}

/** What the store keeps of a QoS 2 message that is not stored itself: its packet identifier, two bytes. */
internal object IdentifierRecord {
    fun encode(
        id: Int,
        memory: BufferFactory,
    ): ByteSegments {
        val out = memory.allocate(2.bytes)
        out.writeByte((id ushr 8).toByte())
        out.writeByte(id.toByte())
        out.resetForRead()
        return byteSegmentsOfChunk(out)
    }

    fun decode(from: ReadBuffer): Int = ((from.readByte().toInt() and 0xFF) shl 8) or (from.readByte().toInt() and 0xFF)
}

/**
 * A subscription the broker holds for the session, or was about to be asked for: [filter] at [qos] with 5.0's [options] (the options
 * byte without its QoS bits) and Subscription Identifier [id]. In the store: one byte for options and QoS, four for the identifier, then the filter.
 */
internal class StoredSubscription(
    val filter: TopicFilter,
    val qos: QoS,
    val options: Int,
    val id: Int,
) {
    /** Whether [other] asks the server for the same. */
    fun isSameAs(other: StoredSubscription): Boolean =
        filter == other.filter && qos == other.qos && options == other.options && id == other.id

    fun encode(memory: BufferFactory): ByteSegments {
        val out = memory.allocate((HEADER + filter.utf8Length).bytes)
        out.writeByte((options or qos.level).toByte())
        for (shift in 24 downTo 0 step 8) out.writeByte((id ushr shift).toByte())
        filter.writeUtf8To(out)
        out.resetForRead()
        return byteSegmentsOfChunk(out)
    }

    sealed interface Decoded {
        class Of(
            val subscription: StoredSubscription,
        ) : Decoded

        class Unreadable(
            val why: StoreFailure,
        ) : Decoded
    }

    companion object {
        private const val HEADER = 5
        private const val QOS_BITS = 0b11

        fun decode(from: ReadBuffer): Decoded {
            val damaged = Decoded.Unreadable(StoreFailure.Damaged("a subscription's record"))
            if (from.remaining() <= HEADER) return damaged
            val options = from.readByte().toInt() and 0xFF
            var id = 0
            repeat(4) { id = (id shl 8) or (from.readByte().toInt() and 0xFF) }
            val qos = QoS.entries.getOrNull(options and QOS_BITS) ?: return damaged
            val text = from.readText(from.remaining())
            return TopicFilter.parse(text).fold({
                Decoded.Of(StoredSubscription(it, qos, options and QOS_BITS.inv(), id))
            }, { damaged })
        }
    }
}

/** What a SUBSCRIBE has the store keep before it is written. */
internal sealed interface Files {
    /** Nothing: the store has the subscription already, or it ends with the process. */
    object Nothing : Files

    class Subscription(
        val subscription: StoredSubscription,
    ) : Files {
        val key: String = subscription.filter.toString()
    }
}
