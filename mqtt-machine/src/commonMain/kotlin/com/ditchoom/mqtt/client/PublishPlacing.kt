@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientCore.Companion.CONTROL_PLACES
import com.ditchoom.mqtt.client.ClientCore.Draft
import com.ditchoom.mqtt.client.ClientCore.LinkDropped
import com.ditchoom.mqtt.client.ClientCore.PlacedNow
import com.ditchoom.mqtt.connection.PublishOp
import com.ditchoom.outcome.Limit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

// A publish's place and its queue slot: what is asked of the session before a message may be queued.

/**
 * Places [draft]'s message, following it with [tracker]. [claim] runs once everything but the queue is settled, with the generation
 * [Retractable.cancel] names this use by: false means that it was given up meanwhile, and nothing is placed. Answers why nothing
 * was placed; null when it was, or was given up. Owns [draft] from here on, however it ends.
 */
internal suspend fun <C, X> ClientCore<C, X>.placeQuestion(
    draft: Draft,
    topic: TopicName,
    qos: QoS,
    extras: X,
    tracker: PublishTracker,
    claim: PlacementClaim,
): PublishAnswer.Over? {
    val op = draft.op
    releaseHeld(op)
    prepare(op, topic, draft.view, qos, Retain.NotRetained, extras)?.let { return it }
    acquirePlace(op)?.let { return it }
    return placeQuestion(op, tracker, claim)
}

/**
 * As [placeQuestion], for a question that need not wait: [NoPlaceNow] when no caller's place is free, and [draft] is then still the
 * caller's. No coroutine.
 */
internal fun <C, X> ClientCore<C, X>.placeQuestionNow(
    draft: Draft,
    topic: TopicName,
    qos: QoS,
    extras: X,
    tracker: PublishTracker,
    claim: PlacementClaim,
): PlacedNow {
    if (!places.tryAcquire()) return PlacedNow.NoPlaceNow
    val op = draft.op
    releaseHeld(op)
    val refused =
        try {
            prepare(op, topic, draft.view, qos, Retain.NotRetained, extras)
        } catch (e: Throwable) {
            owed.release()
            throw e
        }
    if (refused != null) {
        owed.release()
        return PlacedNow.Not(refused)
    }
    val failed = placeQuestion(op, tracker, claim) ?: return PlacedNow.Placed
    return PlacedNow.Not(failed)
}

/** [op] holds a caller's place. */
internal fun <C, X> ClientCore<C, X>.placeQuestion(
    op: ClientPublish,
    tracker: PublishTracker,
    claim: PlacementClaim,
): PublishAnswer.Over? {
    op.tracker = tracker
    op.until = Until.Placed
    // Whoever waits for the response ends with this process.
    op.keeps = PublishOp.Keeps.Identifier
    if (!claim.placed(op, op.generation())) {
        op.tracker = null
        discard(op)
        owed.release()
        return null
    }
    return place(op)
}

internal fun <C, X> ClientCore<C, X>.refusedHandle(why: PublishAnswer.Over): PublishHandle<PublishResult> =
    PublishHandle(MutableStateFlow(PublishState.Ended.Failed(why.unacked())), NothingToTakeBack, 0, ResultShape.Stored)

/**
 * Sizes [op]'s PUBLISH over [view] (the message's own bytes) and admits it to the queue: its bytes are counted against
 * [com.ditchoom.sansio.Limits.maxQueuedSendBytes]. Answers the refusal (nothing was queued; [op] is given back), else null.
 * Throws, with [op] given back, for a topic that cannot be sent.
 */
internal fun <C, X> ClientCore<C, X>.prepare(
    op: ClientPublish,
    topic: TopicName,
    view: ReadBuffer,
    qos: QoS,
    retain: Retain,
    extras: X,
    key: PublishKey = PublishKey.None,
): PublishAnswer.Over? {
    try {
        reset(op.body, topic, view, qos, retain, extras)
    } catch (e: Throwable) {
        discard(op)
        throw e
    }
    op.reuse(op.body, qos)
    op.topic = topic
    op.key = key
    return admit(op, op.body.size.toLong())
}

/** Counts [size] bytes for [op] against the queue's limit; answers the refusal, with [op] given back, when they do not fit. */
internal fun <C, X> ClientCore<C, X>.admit(
    op: ClientPublish,
    size: Long,
): PublishAnswer.NeverLeft? {
    // The app ended its session: nothing is queued for a session that is gone.
    if (closeAsk.load() is ClientCore.CloseAsk.ForGood) {
        discard(op)
        return PublishAnswer.NeverLeft(SessionEnded)
    }
    val allowed = settings.limits.maxQueuedSendBytes.inWholeBytes
    while (true) {
        val held = heldBytes.load()
        if (held + size > allowed) {
            discard(op)
            return PublishAnswer.NeverLeft(PublishQueueFull(Limit.QueuedSendBytes, allowed, held, size))
        }
        if (heldBytes.compareAndSet(held, held + size)) {
            op.heldBytes = size
            return null
        }
    }
}

/**
 * A caller's place for [op]: null when taken. While no link is up a full session refuses at once ([PublishQueueFull] for the
 * messages); while one is, the call waits for a place (its caller is slowed down by the session's own pace).
 */
internal suspend fun <C, X> ClientCore<C, X>.acquirePlace(op: ClientPublish): PublishAnswer.Over? {
    if (places.tryAcquire()) return null
    // Read before the link is looked at: a link that ends after this is seen as an end, never missed.
    val linkAt = linkEnds.value
    if (!machines.online()) return queueFull(op)
    try {
        if (!acquireWhileLinkStays(linkAt)) return queueFull(op)
    } catch (e: Throwable) {
        discard(op)
        throw e
    }
    return null
}

/** [op] is refused for want of a place while no link is up: it is given back, and its caller told how full the queue is. */
private fun <C, X> ClientCore<C, X>.queueFull(op: ClientPublish): PublishAnswer.Over {
    val allowed = (settings.limits.maxInFlightOps - CONTROL_PLACES).toLong()
    discard(op)
    return PublishAnswer.NeverLeft(PublishQueueFull(Limit.InFlightOps, allowed, unsettled().toLong(), 1))
}

/**
 * Waits for a caller's place. False when the link that was up ended first ([linkAt]: the count of ended links when the caller
 * looked): from then on a new caller is refused at once, so one already waiting is too, not held until the next link frees places.
 */
private suspend fun <C, X> ClientCore<C, X>.acquireWhileLinkStays(linkAt: Int): Boolean {
    var held = false
    try {
        coroutineScope {
            val watcher =
                launch {
                    linkEnds.first { it != linkAt }
                    throw LinkDropped()
                }
            places.acquire()
            held = true
            watcher.cancel()
        }
        return true
    } catch (_: LinkDropped) {
        if (held) places.release()
        return false
    } catch (e: CancellationException) {
        if (held) places.release()
        throw e
    }
}

internal suspend fun <C, X> ClientCore<C, X>.awaitPlace(
    op: ClientPublish,
    until: Until,
): PublishAnswer {
    acquirePlace(op)?.let { return it }
    if (until === Until.Placed) {
        op.until = until
        return place(op) ?: PublishAnswer.Placed
    }
    return suspendCancellableCoroutine { waiter ->
        op.waiter = waiter
        op.until = until
        val ended = place(op)
        if (ended != null) waiter.resume(ended)
    }
}

/**
 * As [publish], followed by [tracker] to its end also when its caller leaves, and [claim] is told just before it is placed. Whatever ends
 * it unsent once it was placed is told to [tracker]; what refuses it before that is only answered, or thrown.
 */
internal suspend fun <C, X> ClientCore<C, X>.publishFollowed(
    topic: TopicName,
    payload: ReadBuffer,
    qos: QoS,
    until: Until,
    extras: X,
    tracker: PublishTracker,
    claim: PlacementClaim,
): PublishAnswer {
    val answer = followed(topic, payload, qos, until, extras, tracker, claim)
    if (answer is PublishAnswer.Over) tracker.moved(PublishState.Ended.Failed(answer.unacked()))
    return answer
}

private suspend fun <C, X> ClientCore<C, X>.followed(
    topic: TopicName,
    payload: ReadBuffer,
    qos: QoS,
    until: Until,
    extras: X,
    tracker: PublishTracker,
    claim: PlacementClaim,
): PublishAnswer {
    if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
    val op = publishes.take()
    prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, Retain.NotRetained, extras)?.let { return it }
    acquirePlace(op)?.let { return it }
    return suspendCancellableCoroutine { waiter ->
        op.waiter = waiter
        op.until = until
        op.tracker = tracker
        val _ = claim.placed(op, op.generation())
        val ended = place(op)
        if (ended != null) {
            // Told here too: a caller that left in this moment does not hear the answer.
            tracker.moved(PublishState.Ended.Failed(ended.unacked()))
            waiter.resume(ended)
        }
    }
}
