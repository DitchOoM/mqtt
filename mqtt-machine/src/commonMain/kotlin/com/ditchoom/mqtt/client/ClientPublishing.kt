@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientCore.Draft
import com.ditchoom.mqtt.client.ClientCore.Drafted
import kotlinx.coroutines.flow.MutableStateFlow

// The caller-facing publish calls of a client: each ends at the milestone its QoS asks, or at once when it cannot start.

/**
 * Not itself suspending: a publish that answers once [PublishState.Queued] with a caller's place free now runs to its
 * answer here, with no coroutine frame; anything else is a tail call to [publishSuspending].
 *
 * The queue owns the message from the moment it is placed ([OwnedBytes]): its caller may reuse or free [payload] when this
 * returns or suspends, or when it is cancelled. A QoS 0 publish while no link is Live fails at once ([OfflineNow]).
 */
internal suspend fun <C, X> ClientCore<C, X>.publish(
    topic: TopicName,
    payload: ReadBuffer,
    qos: QoS,
    retain: Retain,
    until: Until,
    extras: X = plain,
    key: PublishKey = PublishKey.None,
): PublishAnswer {
    if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
    if (until !== Until.Placed || !places.tryAcquire()) {
        return publishSuspending(topic, payload, qos, retain, until, extras, key)
    }
    val op = publishes.take()
    val refused =
        try {
            prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)
        } catch (e: Throwable) {
            owed.release()
            throw e
        }
    if (refused != null) {
        owed.release()
        return refused
    }
    op.until = until
    return place(op) ?: PublishAnswer.Placed
}

private suspend fun <C, X> ClientCore<C, X>.publishSuspending(
    topic: TopicName,
    payload: ReadBuffer,
    qos: QoS,
    retain: Retain,
    until: Until,
    extras: X,
    key: PublishKey,
): PublishAnswer {
    val op = publishes.take()
    prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)?.let { return it }
    return awaitPlace(op, until)
}

/**
 * As [publish], for a caller that writes the payload itself: [write] gets the queue's own memory for the message (room for
 * [capacity] bytes), so the payload is written once, straight into it, with no second copy. The generated API uses this.
 */
internal suspend fun <C, X> ClientCore<C, X>.publishWriting(
    topic: TopicName,
    qos: QoS,
    retain: Retain,
    until: Until,
    capacity: Int,
    extras: X = plain,
    write: (WriteBuffer) -> Unit,
): PublishAnswer {
    if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
    // As [publish]: not itself suspending when it answers once placed and a place is free now.
    if (until !== Until.Placed || !places.tryAcquire()) {
        return publishWritingSuspending(topic, qos, retain, until, capacity, extras, write)
    }
    val op = publishes.take()
    val refused =
        try {
            prepare(op, topic, written(op, capacity, before(topic, qos, extras), write), qos, retain, extras)
        } catch (e: Throwable) {
            owed.release()
            throw e
        }
    if (refused != null) {
        owed.release()
        return refused
    }
    op.until = until
    return place(op) ?: PublishAnswer.Placed
}

/**
 * As [publishWriting] where the payload is [value] encoded by [codec]: no closure is made to carry them to the writer. An overflow of
 * the room throws [EncodeOverflow] and a throwing codec [EncodingFailure]; nothing is queued then and the memory is given back.
 */
internal suspend fun <C, X, T> ClientCore<C, X>.publishEncoding(
    topic: TopicName,
    qos: QoS,
    retain: Retain,
    until: Until,
    capacity: Int,
    value: T,
    codec: Encoder<T>,
    extras: X = plain,
    key: PublishKey = PublishKey.None,
): PublishAnswer {
    if (qos == QoS.AtMostOnce && !machines.online()) return offlineNow
    if (until !== Until.Placed || !places.tryAcquire()) {
        return publishEncodingSuspending(topic, qos, retain, until, capacity, value, codec, extras, key)
    }
    val op = publishes.take()
    val refused =
        try {
            prepare(op, topic, writtenEncoded(op, capacity, before(topic, qos, extras), value, codec), qos, retain, extras, key)
        } catch (e: Throwable) {
            owed.release()
            throw e
        }
    if (refused != null) {
        owed.release()
        return refused
    }
    op.until = until
    return place(op) ?: PublishAnswer.Placed
}

private suspend fun <C, X, T> ClientCore<C, X>.publishEncodingSuspending(
    topic: TopicName,
    qos: QoS,
    retain: Retain,
    until: Until,
    capacity: Int,
    value: T,
    codec: Encoder<T>,
    extras: X,
    key: PublishKey,
): PublishAnswer {
    val op = publishes.take()
    prepare(
        op,
        topic,
        writtenEncoded(op, capacity, before(topic, qos, extras), value, codec),
        qos,
        retain,
        extras,
        key,
    )?.let { return it }
    return awaitPlace(op, until)
}

private fun <C, X, T> ClientCore<C, X>.writtenEncoded(
    op: ClientPublish,
    capacity: Int,
    before: Int,
    value: T,
    codec: Encoder<T>,
): ReadBuffer {
    try {
        encodeInto(codec, value, op.owned.writer(capacity, before))
        return op.owned.written()
    } catch (e: Throwable) {
        discard(op)
        throw e
    }
}

private suspend fun <C, X> ClientCore<C, X>.publishWritingSuspending(
    topic: TopicName,
    qos: QoS,
    retain: Retain,
    until: Until,
    capacity: Int,
    extras: X,
    write: (WriteBuffer) -> Unit,
): PublishAnswer {
    val op = publishes.take()
    prepare(op, topic, written(op, capacity, before(topic, qos, extras), write), qos, retain, extras)?.let { return it }
    return awaitPlace(op, until)
}

/** What the caller wrote into [op]'s own memory; [op] is given back if the caller's block throws. */
internal fun <C, X> ClientCore<C, X>.written(
    op: ClientPublish,
    capacity: Int,
    before: Int,
    write: (WriteBuffer) -> Unit,
): ReadBuffer {
    try {
        write(op.owned.writer(capacity, before))
        return op.owned.written()
    } catch (e: Throwable) {
        discard(op)
        throw e
    }
}

internal suspend fun <C, X> ClientCore<C, X>.publishTracked(
    topic: TopicName,
    payload: ReadBuffer,
    qos: QoS,
    retain: Retain,
    extras: X = plain,
    key: PublishKey = PublishKey.None,
): PublishHandle<PublishResult> {
    val op = publishes.take()
    prepare(op, topic, op.owned.copyOf(payload, before(topic, qos, extras)), qos, retain, extras, key)?.let { return refusedHandle(it) }
    // acquirePlace gives [op] back itself on every way out that is not a place.
    acquirePlace(op)?.let { return refusedHandle(it) }
    val tracker = MutableStateFlow<PublishState>(PublishState.Open.Queued)
    op.tracker = ShownState(tracker)
    op.until = Until.Placed
    val generation = op.generation()
    place(op)?.let { failed -> tracker.value = PublishState.Ended.Failed(failed.unacked()) }
    return PublishHandle(tracker, op, generation, ResultShape.Stored)
}

/** As [publishTracked] where the payload is [value] encoded by [codec] into the queue's own memory (see [publishEncoding]). */
internal suspend fun <C, X, T> ClientCore<C, X>.publishTrackedEncoding(
    topic: TopicName,
    qos: QoS,
    retain: Retain,
    capacity: Int,
    value: T,
    codec: Encoder<T>,
    extras: X = plain,
    key: PublishKey = PublishKey.None,
): PublishHandle<PublishResult> {
    val op = publishes.take()
    prepare(op, topic, writtenEncoded(op, capacity, before(topic, qos, extras), value, codec), qos, retain, extras, key)?.let {
        return refusedHandle(it)
    }
    acquirePlace(op)?.let { return refusedHandle(it) }
    val tracker = MutableStateFlow<PublishState>(PublishState.Open.Queued)
    op.tracker = ShownState(tracker)
    op.until = Until.Placed
    val generation = op.generation()
    place(op)?.let { failed -> tracker.value = PublishState.Ended.Failed(failed.unacked()) }
    return PublishHandle(tracker, op, generation, ResultShape.Stored)
}

/**
 * An operation holding a copy of [payload], for a question placed later ([placeQuestion]) or given back ([dropDraft]). Its bytes count
 * against the queue's from now on, as a queued message's do.
 */
internal fun <C, X> ClientCore<C, X>.draft(payload: ReadBuffer): Drafted {
    val op = publishes.take()
    admit(op, payload.remaining().toLong())?.let { return Drafted.No(it.why) }
    return Draft(op, op.owned.copyOf(payload, 0))
}

/** As [draft], the message being [value] encoded by [codec] into the queue's own memory ([capacity] bytes of room), as [publishEncoding] does. */
internal fun <C, X, T> ClientCore<C, X>.draftEncoding(
    capacity: Int,
    value: T,
    codec: Encoder<T>,
): Drafted {
    val op = publishes.take()
    val view = writtenEncoded(op, capacity, 0, value, codec)
    admit(op, view.remaining().toLong())?.let { return Drafted.No(it.why) }
    return Draft(op, view)
}

/** [draft] was not placed and will not be: its memory goes back. */
internal fun <C, X> ClientCore<C, X>.dropDraft(draft: Draft) = discard(draft.op)
