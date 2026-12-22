@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.client.ClientCore.AtEnd
import com.ditchoom.mqtt.client.ClientCore.CloseAsk
import com.ditchoom.mqtt.connection.SessionEnding
import com.ditchoom.mqtt.connection.SessionWord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * The app leaves for good: [Mqtt.endSession]. The first call does it; a second one, at once or later, is answered what the first was; one
 * after [Mqtt.close] changes nothing ([SessionEnd.AlreadyClosed]). Once begun it is not cancelled with its caller: half an end would be a
 * session that is neither kept nor gone.
 *
 * The order is the lane's ([SessionEnding]): the store forgets the session first, in one record, and only when that is durable the broker
 * is told, so a crash at any moment leaves the whole session in the store or none of it, and the broker is never told to forget what the
 * store would resume. Without a store there is nothing to forget in the store: this is [Mqtt.close] that forces the broker to forget too.
 */
internal suspend fun <C, X> ClientCore<C, X>.endSession(within: Duration): SessionEnd {
    val mine = CloseAsk.ForGood(transport.clock.now(), within)
    if (!closeAsk.compareAndSet(CloseAsk.NotYet, mine)) {
        return when (val standing = closeAsk.load()) {
            is CloseAsk.ForGood -> standing.result.await()
            CloseAsk.NotYet, is CloseAsk.Away -> SessionEnd.AlreadyClosed
        }
    }
    val result =
        try {
            withContext(NonCancellable) { endForGood(mine, within) }
        } catch (e: Throwable) {
            // Whoever else asked is not left waiting, whatever happened here.
            mine.result.complete(SessionEnd.AlreadyClosed)
            throw e
        }
    mine.result.complete(result)
    return result
}

private suspend fun <C, X> ClientCore<C, X>.endForGood(
    mine: CloseAsk.ForGood,
    within: Duration,
): SessionEnd {
    val forgot = CompletableDeferred<Pair<SessionEnding.Forgot, SessionEnding.Left>>()
    machines.ending.ask { how, left -> forgot.complete(how to left) }
    val asked =
        select<Pair<SessionEnding.Forgot, SessionEnding.Left>?> {
            forgot.onAwait { it }
            laneOver.onAwait { null }
        } ?: return SessionEnd.AlreadyClosed
    val (how, left) = asked
    val behind = LeftBehind(left.publishes, left.unread, left.subscriptions)
    return when (how) {
        is SessionEnding.Forgot.Stopped -> {
            // What the store holds is as it left it, and the broker is told nothing: the client goes away as close() does.
            leave(within, ClientDisconnect(machines))
            SessionEnd.StoreStopped(how.why)
        }
        SessionEnding.Forgot.Done -> {
            leave(within, ClientDisconnect(machines, SessionWord.Ends))
            when (val at = mine.over.await()) {
                AtEnd.None -> SessionEnd.Ended(ForgetOutcome.Forgotten, behind)
                is AtEnd.Told -> SessionEnd.Ended(at.outcome, behind)
            }
        }
    }
}
