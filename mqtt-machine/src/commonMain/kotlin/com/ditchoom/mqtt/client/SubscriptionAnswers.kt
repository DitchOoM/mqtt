@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.ClientCore.Companion.SESSION_FULL_CODE
import com.ditchoom.mqtt.connection.SessionAtBroker
import com.ditchoom.mqtt.connection.Standing
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.asEnd
import kotlinx.coroutines.CompletableDeferred

// What the broker's answers to a subscription do to the filters a client holds.

/**
 * Lane: [asking]'s SUBSCRIBE of [key] is about to be written, or written again after a lost link ([sent]), with the
 * session [broker] kept. Written when somebody still reads the filter. Otherwise it is dropped: what the broker may hold
 * (a SUBSCRIBE it may have taken in, on a session it kept) is taken back with one UNSUBSCRIBE, and nothing is sent when it
 * was never written or the session is lost.
 */
internal fun <C, X> ClientCore<C, X>.subscribeStanding(
    key: String,
    asking: Stage.Asking,
    sent: Boolean,
    broker: SessionAtBroker,
): Standing {
    val heard =
        when {
            // A fresh session holds nothing: neither this SUBSCRIBE's filter nor what a raise was raising.
            broker == SessionAtBroker.Lost -> Heard.NoSession
            !sent -> Heard.Never
            else -> Heard.MayHold
        }
    return withdrawIfUnread(key, asking, heard)
}

private fun <C, X> ClientCore<C, X>.withdrawIfUnread(
    key: String,
    asking: Stage.Asking,
    heard: Heard,
): Standing =
    when (val withdrawal = book.withdrawAsk(key, asking, heard)) {
        Withdrawal.StillRead -> Standing.Wanted
        Withdrawal.Dropped -> {
            machines.notSubscribed(key)
            Standing.Unwanted
        }
        Withdrawal.Gone -> {
            machines.unsubscribed(key)
            Standing.Unwanted
        }
        is Withdrawal.Restored -> {
            machines.notSubscribed(key)
            takeBackIfOrphaned(key, Place.Wanted)
            Standing.Unwanted
        }
        is Withdrawal.Unwinding -> {
            owed.owe(TakeBack(this, unsubscribeBody(withdrawal.filter), key, withdrawal.leaving))
            Standing.Unwanted
        }
    }

/** Lane: the SUBACK for [asking]'s SUBSCRIBE of [key] carried [code]. True when it granted the filter. */
internal fun <C, X> ClientCore<C, X>.asked(
    key: String,
    asking: Stage.Asking,
    code: Int,
): Boolean {
    if (code >= 0x80) {
        refuseStored(key, asking, End.PeerReset(wire.reasons.subscribeRefusal(code)))
        asking.ask.complete(AskResult.Refused(code))
        return false
    }
    book.grant(key, asking, code)
    machines.subscribed(key)
    asking.ask.complete(AskResult.Granted(code))
    return true
}

/**
 * The SUBSCRIBE of [asking] failed: its readers end with [end], and the filter is dropped, or, when the SUBSCRIBE only
 * raised the QoS, is held at what it was before, for the readers that had it. Answers what is still held.
 */
internal fun <C, X> ClientCore<C, X>.refuse(
    key: String,
    asking: Stage.Asking,
    end: End,
): Held {
    val refusal = book.refuse(key, asking)
    if (refusal !is Refusal.Dropped) return Held.Absent
    for (r in refusal.ended) {
        r.end(end)
        r.release()
    }
    if (refusal.kept !== Held.Absent) takeBackIfOrphaned(key, Place.Wanted)
    return refusal.kept
}

/** Lane: as [refuse], and the store forgets what was asked for: the filter is held as before, or not at all. */
private fun <C, X> ClientCore<C, X>.refuseStored(
    key: String,
    asking: Stage.Asking,
    end: End,
) {
    if (refuse(key, asking, end) === Held.Absent) machines.unsubscribed(key) else machines.notSubscribed(key)
}

/** Lane: a fresh session holds no subscriptions: asks again for every granted filter, one SUBSCRIBE each (one identifier per SUBSCRIBE). */
internal fun <C, X> ClientCore<C, X>.askAgain(keys: List<String>) {
    for (i in keys.indices) {
        val key = keys[i]
        val asking = Stage.Asking(CompletableDeferred())
        val held = book.reask(key, asking)
        if (held === Held.Absent) continue
        val op = Resubscribing(this, subscribeBody(held), key, asking, keys.subList(i + 1, keys.size))
        session.reserve(op, {
            asked(key, asking, SESSION_FULL_CODE)
            askAgain(keys.subList(i + 1, keys.size))
        }, {}) { seq ->
            op.placed(session, seq)
            session.submit(seq)
        }
        return
    }
}

/** Lane: [asking]'s SUBSCRIBE was not written, for [end]: as [askFailed], and the store does not keep it. */
internal fun <C, X> ClientCore<C, X>.notAsked(
    key: String,
    asking: Stage.Asking,
    end: Failure,
) {
    refuseStored(key, asking, end.asEnd())
    asking.ask.complete(AskResult.Failed(end))
}

/** The session ended before [asking]'s SUBSCRIBE was answered: its readers end with [end]. What the store has of the filter stays. */
internal fun <C, X> ClientCore<C, X>.askFailed(
    key: String,
    asking: Stage.Asking,
    end: Failure,
) {
    refuse(key, asking, end.asEnd())
    asking.ask.complete(AskResult.Failed(end))
}

/** Lane: [resubscribing]'s answer is in: the next filter is asked for, then. */
internal fun <C, X> ClientCore<C, X>.askedAgain(rest: List<String>) = askAgain(rest)
