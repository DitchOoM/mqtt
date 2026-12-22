package com.ditchoom.mqtt.connection

import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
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
    /** Its entry in the session's store, 0 when the store does not have it. */
    val entry: Long = 0,
    /** How it counts until its handler is done. */
    val unread: Unread = Unread.NotCounted,
) {
    /** Lane: the store was told that the handler is done with it. */
    var isNoted = false

    val state = AtomicLong(OPEN)

    /**
     * The handler's settle ([how]), from any thread. Open: it is recorded, for a redelivery that comes later. Settled already: it
     * says so. Linked to a place a redelivery reserved: [answerPlace] settles that place. When the place was dropped with its link
     * ([Settle.Superseded]) the lane had put this orphan back to open before it dropped the place, so the next look finds that; a
     * place still named after it was superseded was retired: nothing waits for this settle.
     */
    fun settle(
        how: Settlement,
        answerPlace: (Long) -> Settle,
    ): Settle {
        var superseded = NOTHING
        while (true) {
            val s = state.load()
            if (s == superseded) return Settle.Superseded
            when (kind(s)) {
                OPEN -> if (state.compareAndSet(s, if (how == Settlement.Done) DONE else ABANDONED)) return Settle.Settled
                DONE, ABANDONED -> return Settle.AlreadySettled
                else -> {
                    val settled = answerPlace(place(s))
                    if (settled != Settle.Superseded) return settled
                    superseded = s
                }
            }
        }
    }

    /**
     * The lane's side: a redelivery reserved place [seq]. When the handler has not finished, it answers [seq] later (this orphan is
     * linked to it); when it has, [answer] gets what it said, now.
     */
    fun adopt(
        seq: Long,
        answer: (Settlement) -> Unit,
    ) {
        val seen = state.load()
        if (seen != OPEN || !state.compareAndSet(seen, linked(seq))) {
            answer(if (state.load() == ABANDONED) Settlement.Abandoned else Settlement.Done)
        }
    }

    /** Whether its handler is done and no redelivery waited for it. */
    val isDone: Boolean get() = kind(state.load()).let { it == DONE || it == ABANDONED }

    /** Whether place [seq], which a redelivery reserved, waits for this orphan's handler. */
    fun answers(seq: Long): Boolean = state.load() == linked(seq)

    /** The lane's side: the link ended and the redelivery's place is dropped next: the orphan waits for its handler again. */
    fun linkEnded() {
        val seen = state.load()
        if (isLinked(seen)) state.compareAndSet(seen, OPEN)
    }

    companion object {
        const val OPEN = 0L
        const val DONE = 1L
        const val ABANDONED = 2L
        private const val LINKED = 3L

        /** No state: a [LINKED] kind of place -1. */
        private const val NOTHING = -1L

        fun linked(seq: Long): Long = (seq shl 2) or LINKED

        fun kind(state: Long): Long = state and 3L

        fun isLinked(state: Long): Boolean = kind(state) == LINKED

        /** The place a [linked] state names. */
        fun place(state: Long): Long = state ushr 2
    }
}
