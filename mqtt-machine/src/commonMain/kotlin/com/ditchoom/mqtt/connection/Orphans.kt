package com.ditchoom.mqtt.connection

import kotlin.concurrent.atomics.AtomicLong

/**
 * A QoS 2 message whose handler was still running when its link ended: its ring place was dropped with the link, but the
 * message is not forgotten, so the broker's redelivery (DUP) on the resumed session does not run the handler a second time.
 * The place's number [old] is what the handler settles by; [state] says what became of it, one compare-and-set per change:
 * still [OPEN], settled [DONE] or [ABANDONED] (no redelivery yet to answer), or [linked] to a place that a redelivery
 * reserved on a later link, which the settle of [old] settles in turn.
 */
internal class Orphan(
    val id: Int,
    val old: Long,
) {
    val state = AtomicLong(OPEN)

    companion object {
        const val OPEN = 0L
        const val DONE = 1L
        const val ABANDONED = 2L
        private const val LINKED = 3L

        fun linked(seq: Long): Long = (seq shl 2) or LINKED

        fun kind(state: Long): Long = state and 3L

        fun isLinked(state: Long): Boolean = kind(state) == LINKED

        /** The place a [linked] state names. */
        fun place(state: Long): Long = state ushr 2
    }
}
