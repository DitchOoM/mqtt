@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.mqtt.client.ClientCore.Companion.EXPECTED
import com.ditchoom.mqtt.client.ClientCore.Lasts
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.From
import com.ditchoom.mqtt.connection.HandOut
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.SubscriptionIds
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settlement
import kotlinx.coroutines.flow.first

// What reaches a client's readers: matching an inbound message to its routes, and the hand-back of each one handled.

/** Whether all [n] matched subscriptions, of which there is one at least, mean nothing beyond this client. */
internal fun <C, X> ClientCore<C, X>.endsWithTheClient(n: Int): Boolean {
    for (i in 0 until n) if (matched[i]!!.lasts == Lasts.WithTheSession) return false
    return n > 0
}

/** A subscription began to receive. Any thread. */
internal fun <C, X> ClientCore<C, X>.readerCame() {
    if (!machines.keepsMessages) return
    look.store(1)
    session.laneWake.wake()
}

/** The catch-all as the one match, or [none] when the application set none. */
internal fun <C, X> ClientCore<C, X>.catchAllOr(none: Int): Int {
    matched[0] = catchAll ?: return none
    return 1
}

/** Whether all [n] matched subscriptions take a message now; if one does not, it waits for all of them, and so does what comes after it. */
internal fun <C, X> ClientCore<C, X>.takes(
    n: Int,
    from: From,
): Boolean {
    for (i in 0 until n) {
        val r = matched[i]!!
        val isFull = !r.handoff.hasRoom() && r.handoff.endedWith() == null
        if (isFull) roomWanted.store(1)
        // One that ended meanwhile lets go of what arrives for it, as ever; what waited stays for the next.
        val gone = from == From.Waiting && r.handoff.endedWith() != null
        if (isFull || gone || r.turn == Route.Turn.Behind || (from == From.Waiting && !r.isRead)) {
            behind(n)
            return false
        }
    }
    return true
}

internal fun <C, X> ClientCore<C, X>.behind(n: Int) {
    for (i in 0 until n) {
        matched[i]!!.turn = Route.Turn.Behind
        matched[i] = null
    }
}

internal fun <C, X> ClientCore<C, X>.epochNow(): Int = epoch.load()

/**
 * Lane: fills [matched] with the subscriptions [kept] is for; answers how many, or [EXPECTED] when only one of an earlier process
 * matches, whose reader has not come.
 */
internal fun <C, X> ClientCore<C, X>.matching(
    kept: ByteSegments,
    topic: InboundTopic,
    carries: CarriedIds,
): Int {
    val bytes = kept.onlyRun()
    val layout = wire.inbound(bytes)
    if (retired.load().isNotEmpty()) sweep()
    val now = book.snapshot()
    val all = now.present
    if (matched.size <= all.size) matched = arrayOfNulls(all.size + 1)
    val at = bytes.position() + layout.topicOffset
    // 5.0 names the subscriptions a message is for: look them up (the machine's walk of the properties found them). A
    // message that names none is matched by its topic.
    val carried = if (wire.subscriptionIds == SubscriptionIds.Supported) carries.count else 0
    if (carried > 0) return routeByIds(now, carries, carried, bytes, at, layout.topicLength)
    var n = 0
    when (topic) {
        InboundTopic.InFrame -> for (r in all) if (r.matches(bytes, at, layout.topicLength)) matched[n++] = r
        is InboundTopic.Resolved -> for (r in all) if (r.matches(topic.name)) matched[n++] = r
    }
    if (n > 0) return n
    for (h in now.expected) if (h.expects(bytes, at, layout.topicLength)) return EXPECTED
    return 0
}

internal fun <C, X> ClientCore<C, X>.deliver(
    kept: ByteSegments,
    topic: InboundTopic,
    carries: CarriedIds,
    seq: Seq,
    ordered: Boolean,
    found: Int,
    lasts: Lasts = Lasts.WithTheClient,
) {
    val bytes = kept.onlyRun()
    val layout = wire.inbound(bytes)
    var n = found
    if (n == 0) {
        unmatchedCount.addAndFetch(1)
        n = catchAllOr(0)
        if (n == 0) {
            kept.close()
            if (ordered) machines.places.settle(seq, Settlement.Done)
            return
        }
    }
    val d = deliveries.take()
    d.kept.put(handleOf(kept))
    if (ordered && seq.raw >= 0 && machines.keepsMessages) handedAt[seq.raw.rem(handedAt.size).toInt()] = d
    d.seq = seq
    d.ordered = ordered
    d.layout = layout
    d.topic = topic
    if (topic is InboundTopic.Resolved) topic.retain()
    d.epoch = epoch.load()
    d.bytes = bytes
    d.from = bytes.position()
    d.length = bytes.remaining()
    d.primary = d
    d.abandoned.store(0)
    // What ends with this client is not repeated by a later one, and its handler may be what another one waits for.
    if (ordered && machines.keepsMessages && lasts == Lasts.WithTheSession) d.handOut.counted() else d.handOut.always()
    d.pending.store(n)
    for (i in 0 until n) {
        val r = matched[i]!!
        matched[i] = null
        val entry =
            if (i == 0) {
                d
            } else {
                // A reader's own view (ReadView) re-points at the primary's bytes: no slice per extra reader.
                deliveries.take().also { it.primary = d }
            }
        if (!r.offer(entry)) drop(entry)
    }
}

/**
 * Lane: the readers of the filters whose identifiers the first [carried] of [ids] name, once each. Allocates nothing. In a session an
 * earlier process began, an identifier may be one that process retired, for a message the server queued then: it counts only for a
 * filter the topic ([length] bytes at [at] of [bytes]) matches.
 */
private fun <C, X> ClientCore<C, X>.routeByIds(
    now: FilterTable,
    ids: CarriedIds,
    carried: Int,
    bytes: ReadBuffer,
    at: Int,
    length: Int,
): Int {
    var n = 0
    var expected = 0
    for (i in 0 until carried) {
        val id = ids.values[i]
        if (carriedBefore(ids, id, i)) continue
        val held = now.byId(id)
        if (held.reader is Reader.Expected) {
            if (held.expects(bytes, at, length)) expected = EXPECTED
            continue
        }
        for (r in held.routes) if (!machines.stored.exists || r.matches(bytes, at, length)) matched[n++] = r
    }
    return if (n > 0) n else expected
}

private fun <C, X> ClientCore<C, X>.carriedBefore(
    ids: CarriedIds,
    id: Int,
    upTo: Int,
): Boolean {
    for (j in 0 until upTo) if (ids.values[j] == id) return true
    return false
}

/** [entry]'s handler is gone: it lets go of the message unhandled. Any thread. */
internal fun <C, X> ClientCore<C, X>.drop(entry: Delivery) {
    entry.primary.handOut.dropped(machines.handlers)
    finish(entry, failed = false)
}

/** One handler is done with [entry]; the last one releases the bytes and settles the place, unless it was withheld from them. Any thread. */
internal fun <C, X> ClientCore<C, X>.finish(
    entry: Delivery,
    failed: Boolean,
) {
    val p = entry.primary
    if (failed) p.abandoned.store(1)
    if (entry !== p) {
        entry.primary = entry
        deliveries.give(entry)
    }
    if (p.pending.addAndFetch(-1) != 0) return
    val seq = p.seq
    val ordered = p.ordered
    val how = if (p.abandoned.load() != 0) Settlement.Abandoned else Settlement.Done
    val ended = p.handOut.end()
    p.bytes = ReadBuffer.EMPTY_BUFFER
    val resolved = p.topic
    p.topic = InboundTopic.InFrame
    if (resolved is InboundTopic.Resolved) resolved.release()
    p.kept.end { byteSegmentsOf(it).close() }
    deliveries.give(p)
    if (ordered && ended != HandOut.Ended.Withheld) machines.places.settle(seq, how)
    // After the settle: whoever waits for the handlers finds the place settled.
    if (ended == HandOut.Ended.Handled) machines.handlers.end()
    if (roomWanted.load() != 0) readerCame()
}

internal fun <C, X> ClientCore<C, X>.failed(failure: HandlerFailure) {
    failures.tryEmit(failure)
}
