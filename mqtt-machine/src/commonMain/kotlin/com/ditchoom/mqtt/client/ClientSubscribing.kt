@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.ClientCore.Lasts
import com.ditchoom.outcome.End
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.cancellation.CancellationException

// A client's subscribe and unsubscribe, and the callers' places they hold.

/** A route for [request]: its filter encoded once, in the memory in scope. */
context(memory: BufferFactory)
internal fun <C, X> ClientCore<C, X>.open(
    request: MqttSubscribe,
    lasts: Lasts,
): Route = Route(this, request, queueCapacity, EncodedTopic.encode(request.filter.withoutShare()), lasts)

/**
 * Subscribes as [request] says. [options] are the subscription options as the server holds them (5.0's options byte
 * without the QoS bits): what a second reader of the filter must ask the same of. 3.1.1 has none, so 0. [lasts] is how long its
 * messages mean something.
 */
internal suspend fun <C, X> ClientCore<C, X>.subscribe(
    request: MqttSubscribe,
    options: Int = 0,
    lasts: Lasts = Lasts.WithTheSession,
): CallResult<Route> {
    val route = context(transport.memory) { open(request, lasts) }
    while (true) {
        // A place first: nothing is in the table yet, so leaving here undoes nothing.
        try {
            places.acquire()
        } catch (left: CancellationException) {
            route.release()
            throw left
        }
        when (val join = book.enter(route, options)) {
            is Join.Send -> return send(route, join.held, join.asking)
            is Join.Share -> {
                owed.release()
                return share(route, join.held)
            }
            is Join.Wait -> {
                owed.release()
                try {
                    join.until.join()
                } catch (left: CancellationException) {
                    route.release()
                    throw left
                }
            }
            is Join.Refused -> {
                owed.release()
                route.release()
                return CallResult.failed(join.failure)
            }
        }
    }
}

internal suspend fun <C, X> ClientCore<C, X>.send(
    route: Route,
    held: Held,
    asking: Stage.Asking,
): CallResult<Route> {
    val body =
        try {
            subscribeBody(held)
        } catch (e: Throwable) {
            owed.release()
            val end = End.Threw(e)
            refuse(held.key, asking, end)
            asking.ask.complete(AskResult.Failed(end))
            throw e
        }
    val op = AwaitedSubscribe(this, body, route, held, asking)
    return await(op).fold({ codes ->
        val code = codes.firstOrNull() ?: 0
        if (code >= 0x80) CallResult.failed(SubscribeRefused(wire.reasons.subscribeRefusal(code))) else CallResult.ok(route)
    }, { CallResult.failed(it) })
}

internal suspend fun <C, X> ClientCore<C, X>.share(
    route: Route,
    held: Held,
): CallResult<Route> {
    val stage = held.stage
    if (stage !is Stage.Asking) return CallResult.ok(route)
    val answer =
        try {
            stage.ask.await()
        } catch (left: CancellationException) {
            callerLeft(route)
            takeBackIfOrphaned(route.key, Place.Wanted)
            throw left
        }
    return when (answer) {
        is AskResult.Granted -> CallResult.ok(route)
        is AskResult.Refused -> CallResult.failed(SubscribeRefused(wire.reasons.subscribeRefusal(answer.code)))
        is AskResult.Failed -> CallResult.failed(answer.failure)
        // The lane dropped the SUBSCRIBE because nobody read the filter: a reader that waits here is one, so this is not reached.
        AskResult.Withdrawn -> CallResult.failed(End.WeFinished)
    }
}

/**
 * Ends [route]'s stream. The last reader of a filter sends its UNSUBSCRIBE and answers once it is answered; any other
 * reader just leaves: the broker keeps the subscription for those who remain.
 */
internal suspend fun <C, X> ClientCore<C, X>.unsubscribe(route: Route): CallResult<Unit> {
    places.acquire()
    callerLeft(route)
    return when (val claim = book.claim(route.key)) {
        Claim.None -> {
            owed.release()
            CallResult.ok(Unit)
        }
        is Claim.Won -> {
            val op = AwaitedUnsubscribe(this, unsubscribeBody(claim.filter), route.key, claim.leaving)
            await(op).fold({ CallResult.ok(Unit) }, { CallResult.failed(it) })
        }
    }
}

/**
 * Places [op] and waits for its answer. The caller's place is freed once the answer is taken; an answer the caller
 * left before taking goes to [Awaited.answerDropped]. A subscribe whose caller leaves while it waits drops its route at once.
 */
internal suspend fun <C, X> ClientCore<C, X>.await(op: Awaited): CallResult<IntArray> {
    val answer =
        suspendCancellableCoroutine { waiter ->
            op.waiter = waiter
            waiter.invokeOnCancellation { op.callerLeft() }
            session.reserve(op, { op.ended(SessionOverfull(settings.limits.maxInFlightOps)) }, { end ->
                op.ended(end)
            }) { seq ->
                op.placed(session, seq)
                session.submit(seq)
                op.submitted()
            }
        }
    owed.release()
    return answer
}

internal fun <C, X> ClientCore<C, X>.releasePlace() = owed.release()

/** A reader is gone: nothing more is routed to [route], and what it holds is acknowledged. Any thread. */
internal fun <C, X> ClientCore<C, X>.callerLeft(route: Route) {
    if (!route.leaves()) return
    withdraw(route)
    route.end(End.WeFinished)
    retire(route)
}

internal fun <C, X> ClientCore<C, X>.withdraw(route: Route) = book.withdraw(route)

/**
 * [route] is out of the table: its filter bytes go back on the lane (the next delivery, or the end of the run), because
 * the lane may be matching a snapshot that still holds it. Any thread.
 */
internal fun <C, X> ClientCore<C, X>.retire(route: Route) {
    while (true) {
        val now = retired.load()
        if (retired.compareAndSet(now, now + route)) break
    }
    if (laneEnded) sweep()
}

/** Gives back the filter bytes of every retired route. Lane, or after it ended. */
internal fun <C, X> ClientCore<C, X>.sweep() {
    for (r in retired.exchange(emptyList())) r.release()
}

/**
 * Sends the UNSUBSCRIBE for [key] when it is granted and nobody reads it any more, nobody waiting for the answer. With
 * [Place.Kept], a caller's place was kept for it and is freed when it is answered, or at once when nothing is sent. With
 * [Place.Wanted] it takes a caller's place when one is free, and waits for one when none is: it is never dropped, so the
 * broker never keeps a subscription nobody reads.
 */
internal fun <C, X> ClientCore<C, X>.takeBackIfOrphaned(
    key: String,
    place: Place,
) {
    when (val claim = book.claim(key)) {
        Claim.None -> if (place === Place.Kept) owed.release()
        is Claim.Won -> {
            val op = TakeBack(this, unsubscribeBody(claim.filter), key, claim.leaving)
            if (place === Place.Kept) startTakeBack(op) else owed.owe(op)
        }
    }
}

/** Sends [op] on the caller's place this holds; the place goes back when [op] is over. */
internal fun <C, X> ClientCore<C, X>.startTakeBack(op: TakeBack) {
    session.reserve(op, { op.ended(SessionOverfull(settings.limits.maxInFlightOps)) }, { end ->
        op.ended(end)
    }) { seq ->
        op.placed(session, seq)
        session.submit(seq)
    }
}

/** The UNSUBSCRIBE for [leaving] is over (answered, or the session ended): the filter is gone. */
internal fun <C, X> ClientCore<C, X>.leftBroker(
    key: String,
    leaving: Stage.Leaving,
) = book.left(key, leaving)

/** The sender of [asking]'s SUBSCRIBE left before taking its answer: with the filter [granted] and nobody else reading it, it is taken back. */
internal fun <C, X> ClientCore<C, X>.answerDropped(
    route: Route,
    granted: Boolean,
) {
    callerLeft(route)
    if (granted) takeBackIfOrphaned(route.key, Place.Kept) else owed.release()
}
