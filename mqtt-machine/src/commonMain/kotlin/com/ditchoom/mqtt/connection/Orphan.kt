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
) {
    val state = AtomicLong(OPEN)

    /**
     * The handler's settle ([how]), from any thread. Open: it is recorded, for a redelivery that comes later. Settled already: it
     * says so. Linked to a place a redelivery reserved: [answerPlace] settles that place; when the place was dropped with its link
     * ([Settle.Superseded]) the lane puts this orphan back to open next, so it looks again, until the orphan is open or no longer
     * [listed].
     */
    fun settle(
        how: Settlement,
        listed: () -> Boolean,
        answerPlace: (Long) -> Settle,
    ): Settle {
        while (true) {
            val s = state.load()
            when (kind(s)) {
                OPEN -> if (state.compareAndSet(s, if (how == Settlement.Done) DONE else ABANDONED)) return Settle.Settled
                DONE, ABANDONED -> return Settle.AlreadySettled
                else -> {
                    val settled = answerPlace(place(s))
                    if (settled != Settle.Superseded) return settled
                    if (!listed()) return Settle.Superseded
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

    /** The lane's side: the link ended and dropped the redelivery's place: the orphan waits for its handler again. */
    fun linkEnded() {
        val seen = state.load()
        if (isLinked(seen)) state.compareAndSet(seen, OPEN)
    }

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
