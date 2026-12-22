package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import kotlin.jvm.JvmInline

/**
 * What a call may not do, by the server's CONNACK (5.0 §3.2.2.3): the limit a PUBLISH or a SUBSCRIBE is over, or [None].
 * Its [ordinal] is carried in an operation's outcome.
 */
internal enum class OverLimit {
    None,
    MaximumQoS,
    RetainAvailable,
    MaximumPacketSize,
    TopicAliasMaximum,
    WildcardSubscriptions,
    SharedSubscriptions,
    ;

    companion object {
        private val all = entries.toTypedArray()

        fun ofOrdinal(ordinal: Int): OverLimit = all[ordinal]
    }
}

/** What a SUBSCRIBE's filters use, for the server's Wildcard and Shared Subscription Available (§3.2.2.3.11, §3.2.2.3.13). */
internal enum class FilterUse(
    val wildcard: OverLimit,
    val shared: OverLimit,
) {
    Plain(OverLimit.None, OverLimit.None),
    Wildcard(OverLimit.WildcardSubscriptions, OverLimit.None),
    Shared(OverLimit.None, OverLimit.SharedSubscriptions),
    SharedWildcard(OverLimit.WildcardSubscriptions, OverLimit.SharedSubscriptions),
    ;

    /** What a SUBSCRIBE using this and [filter] too uses. A valid filter holds a wildcard only as a whole level, and a share name holds none. */
    fun and(filter: TopicFilter): FilterUse {
        val wildcard = wildcard != OverLimit.None || filter.toString().let { '+' in it || '#' in it }
        val shared = shared != OverLimit.None || filter.isShared
        return when {
            wildcard && shared -> SharedWildcard
            wildcard -> Wildcard
            shared -> Shared
            else -> Plain
        }
    }
}

/**
 * What the server of the current link limits the client to, as its CONNACK said: one immutable word, so the lane writes
 * it once per link and any thread reads it, allocating nothing. [None] is what a link that is not up (or 3.1.1, which has
 * none of this) is under: it refuses nothing.
 *
 * Bits 0-1 the Maximum QoS; 2 Retain not available; 3 Wildcard Subscriptions not available; 4 Shared Subscriptions not
 * available; 5 the Topic Alias Maximum (bits 8-23) is the server's, not unknown; bits 32-63 the Maximum Packet Size, 0 for none.
 */
@JvmInline
internal value class LinkLimits(
    val raw: Long,
) {
    val maximumQoS: QoS get() = QOS[(raw and 0b11).toInt()]
    val topicAliasMaximum: Int get() = ((raw ushr 8) and 0xFFFF).toInt()
    val maximumPacketSize: Long get() = raw ushr 32

    fun withMaximumQoS(qos: QoS): LinkLimits = LinkLimits((raw and 0b11L.inv()) or qos.level.toLong())

    fun withoutRetain(): LinkLimits = LinkLimits(raw or NO_RETAIN)

    fun withoutWildcards(): LinkLimits = LinkLimits(raw or NO_WILDCARD)

    fun withoutShared(): LinkLimits = LinkLimits(raw or NO_SHARED)

    fun withTopicAliasMaximum(maximum: Int): LinkLimits =
        LinkLimits((raw and (0xFFFFL shl 8).inv()) or ALIAS_BOUND or (maximum.toLong() shl 8))

    /** [bytes] 0 is none. */
    fun withMaximumPacketSize(bytes: Long): LinkLimits = LinkLimits((raw and 0xFFFF_FFFFL) or (bytes shl 32))

    /** The limit a PUBLISH of [qos] built as [body] is over, the first of QoS, Retain, Topic Alias, then size; [OverLimit.None] when it is not over any. */
    fun overForPublish(
        qos: QoS,
        body: PublishBody,
    ): OverLimit =
        when {
            qos.level > maximumQoS.level -> OverLimit.MaximumQoS
            raw and NO_RETAIN != 0L && body.retain == Retain.Retained -> OverLimit.RetainAvailable
            raw and ALIAS_BOUND != 0L && body.topicAlias > topicAliasMaximum -> OverLimit.TopicAliasMaximum
            exceeds(body.size) -> OverLimit.MaximumPacketSize
            else -> OverLimit.None
        }

    /** The limit a SUBSCRIBE or UNSUBSCRIBE built as [body] is over; [OverLimit.None] when it is not over any. */
    fun overForList(body: ListBody): OverLimit =
        when {
            raw and NO_WILDCARD != 0L && body.use.wildcard != OverLimit.None -> OverLimit.WildcardSubscriptions
            raw and NO_SHARED != 0L && body.use.shared != OverLimit.None -> OverLimit.SharedSubscriptions
            exceeds(body.size) -> OverLimit.MaximumPacketSize
            else -> OverLimit.None
        }

    /** The number [over] limits to, for the failure that names it: a QoS level, a size in bytes, an alias; 0 for the flags. */
    fun valueOf(over: OverLimit): Long =
        when (over) {
            OverLimit.MaximumQoS -> maximumQoS.level.toLong()
            OverLimit.MaximumPacketSize -> maximumPacketSize
            OverLimit.TopicAliasMaximum -> topicAliasMaximum.toLong()
            else -> 0L
        }

    private fun exceeds(size: Int): Boolean {
        val limit = maximumPacketSize
        return limit != 0L && size > limit
    }

    companion object {
        /**
         * How many payload bytes the PUBLISH of [size] bytes with [payloadBytes] of payload could carry within [maximum] bytes, the
         * same topic, QoS and properties: 0 or more. The limit counts the whole packet and Remaining Length's own width grows with
         * the size (1 byte to 127, 2 to 16383, 3 to 2097151, 4 after), so this tries each width. Only for a refusal: it is not on the hot path.
         */
        fun payloadRoom(
            size: Int,
            payloadBytes: Int,
            maximum: Long,
        ): Int {
            var remaining = -1L
            for (width in 1..4) {
                val candidate = size - 1L - width
                if (candidate >= 0 && vbiBytes(candidate) == width) remaining = candidate
            }
            if (remaining < 0) return 0
            val fixed = remaining - payloadBytes
            var room = 0L
            for (width in 1..4) {
                val most = minOf(maximum - 1 - width, VBI_MAX[width - 1])
                if (most >= VBI_MIN[width - 1] && most - fixed > room) room = most - fixed
            }
            return room.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        private fun vbiBytes(value: Long): Int =
            when {
                value < 128 -> 1
                value < 16_384 -> 2
                value < 2_097_152 -> 3
                else -> 4
            }

        private val VBI_MIN = longArrayOf(0, 128, 16_384, 2_097_152)
        private val VBI_MAX = longArrayOf(127, 16_383, 2_097_151, 268_435_455)
        private val QOS = QoS.entries.toTypedArray()
        private const val NO_RETAIN = 1L shl 2
        private const val NO_WILDCARD = 1L shl 3
        private const val NO_SHARED = 1L shl 4
        private const val ALIAS_BOUND = 1L shl 5

        /** No limit: a link that is not up, or 3.1.1's. */
        val None: LinkLimits = LinkLimits(QoS.ExactlyOnce.level.toLong())
    }
}
