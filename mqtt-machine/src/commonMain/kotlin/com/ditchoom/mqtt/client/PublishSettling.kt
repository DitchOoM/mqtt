@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.connection.LinkLimits
import com.ditchoom.mqtt.connection.ListBody
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.OverLimit
import com.ditchoom.mqtt.connection.PublishOp
import com.ditchoom.mqtt.connection.SessionAtBroker
import com.ditchoom.mqtt.connection.Standing
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.call.Session

// What a publish gives back when it ends: its place, its bytes, its count, and the answers that name why.

/** [op] never got a place: its bytes are not counted any more and it goes back to the pool. */
internal fun <C, X> ClientCore<C, X>.discard(op: ClientPublish) {
    releaseHeld(op)
    trimOrFree(op)
    publishes.give(op)
}

/** [op]'s message is over: its bytes are kept for the next one, unless the client has ended and nobody will free them later. */
private fun <C, X> ClientCore<C, X>.trimOrFree(op: ClientPublish) {
    if (laneEnded) op.owned.free() else op.owned.trim()
}

/** Gives back the bytes [op] was counted for, once. */
internal fun <C, X> ClientCore<C, X>.releaseHeld(op: ClientPublish) {
    val bytes = op.heldBytes
    if (bytes == 0L) return
    op.heldBytes = 0
    giveBytes(bytes)
}

/** [bytes] leave the queue's count. */
internal fun <C, X> ClientCore<C, X>.giveBytes(bytes: Long) {
    heldBytes.addAndFetch(-bytes)
}

/**
 * Use [generation] of [op] was taken back: the lane lets go of it now, not when it would have written it. While no link took it in, the
 * session gives it up ([Session.cancelQueued]) and tells it on the lane ([ClientPublish.cancelled]); else the lane finds it in its queue.
 */
internal fun <C, X> ClientCore<C, X>.letGo(
    op: ClientPublish,
    generation: Long,
) {
    // Not in the session's queue yet: whoever places it sees the take-back and comes here ([place]). Asked earlier, the session would
    // free its slot without telling the lane, and nobody would give the caller's place back.
    if (!op.wasSubmitted(generation)) return
    val at = op.seq
    // Still that use after its place was read: the place is not the next use's.
    if (op.generation() != generation || session.cancelQueued(at) == QueuedCancel.Cancelled) return
    machines.sends.lookAgain()
    session.laneWake.wake()
}

/** [op]'s caller left. Any thread. */
internal fun <C, X> ClientCore<C, X>.subscriberLeft(op: AwaitedSubscribe) {
    while (true) {
        val now = leavers.load()
        if (leavers.compareAndSet(now, now + op)) break
    }
    machines.sends.lookAgain()
    session.laneWake.wake()
}

/**
 * Lane: a SUBSCRIBE no link has run, whose caller left and whose filter nobody else reads, is given up now, as a message taken back is.
 * One that a link took in is the machines' to look after; one that was written keeps its place until the broker is asked again.
 */
internal fun <C, X> ClientCore<C, X>.giveUpUnread() {
    if (leavers.load().isEmpty()) return
    for (op in leavers.exchange(emptyList())) {
        if (op.isRan || op.standing(SessionAtBroker.Kept) !== Standing.Unwanted) continue
        val _ = session.cancelQueued(op.seq)
    }
}

/** Lane: the session gave up a SUBSCRIBE ([giveUpUnread]): its place goes back with this pass's. */
internal fun <C, X> ClientCore<C, X>.placeGivenUp() {
    givenUp++
}

/** Lane: the session gave [op] up, and it is never used again ([com.ditchoom.sansio.CancelledOpReused]): it leaves the client for good. */
internal fun <C, X> ClientCore<C, X>.retire(op: ClientPublish) {
    val _ = op.claimDone()
    op.owned.free()
    made.retire(op)
    givenUp++
}

/**
 * Reserves and submits [op]; answers the failure when the session has ended for good, or when the link that is up says
 * (CONNACK) it takes no such PUBLISH, else null. A link that is not up has said nothing yet: the call is queued and the
 * machine checks it against the limits of the link it is written on.
 */
internal fun <C, X> ClientCore<C, X>.place(op: ClientPublish): PublishAnswer.Over? {
    if (op.qos == QoS.AtMostOnce && !machines.online()) {
        op.waiter = null
        recycle(op)
        return offlineNow
    }
    op.placedAt = transport.clock.now().raw
    counted(op)
    op.visibleGeneration = op.generation()
    val limits = machines.limitsNow()
    val over = limits.overForPublish(op.qos, op.body)
    if (over != OverLimit.None) {
        op.waiter = null
        recycle(op)
        return PublishAnswer.NeverLeft(publishOverLimit(over, limits.valueOf(over), op, MqttOutcome.OVER_LIMIT))
    }
    return session.reserve(op, { overfull(op) }, { end ->
        op.waiter = null
        recycle(op)
        PublishAnswer.NeverLeft(end)
    }) { seq ->
        val generation = op.generation()
        op.placed(session, seq)
        session.submit(seq)
        op.isSubmitted(generation)
        // Taken back since it was offered to be: see [letGo].
        if (op.isTakenBack(generation)) letGo(op, generation)
        null
    }
}

/** How [op], settled as [o], ended without the server's yes; null when it did not. */
internal fun <C, X> ClientCore<C, X>.overOf(
    op: PublishOp,
    o: MqttOutcome,
): PublishAnswer.Over? =
    when (o.kind) {
        MqttOutcome.WRITTEN, MqttOutcome.ACKED, MqttOutcome.COMPLETED -> null
        MqttOutcome.REFUSED -> PublishAnswer.BrokerSaidNo(wire.reasons.publishRefusal(o.reason))
        MqttOutcome.OVER_LIMIT -> PublishAnswer.NeverLeft(publishOverLimit(o.over, o.limit, op, o.kind))
        // Written on an earlier link, and now over what the new link allows: it may have arrived.
        MqttOutcome.RESEND_OVER_LIMIT -> PublishAnswer.MayHaveArrived(publishOverLimit(o.over, o.limit, op, o.kind))
        MqttOutcome.NOT_SENT_OFFLINE -> offlineNow
        MqttOutcome.NOT_SENT_EXPIRED -> PublishAnswer.NeverLeft(MessageExpired)
        MqttOutcome.NOT_SENT_TAKEN_BACK -> PublishAnswer.NeverLeft(PublishCancelled)
        MqttOutcome.NOT_STORED -> PublishAnswer.NeverLeft(op.notStored())
        MqttOutcome.STILL_STORED -> PublishAnswer.InTheStore(machines.whyStillStored(), op.key)
        MqttOutcome.NOT_SENT_SESSION_ENDED -> PublishAnswer.NeverLeft(SessionEnded)
        MqttOutcome.SENT_SESSION_ENDED -> PublishAnswer.MayHaveArrived(SessionEnded)
        MqttOutcome.NOT_SENT_RELEASE_FAILED -> PublishAnswer.NeverLeft(IdentifiersNotReleased)
        else -> PublishAnswer.MayHaveArrived(SessionDiscarded)
    }

/** The failure of [op], over [over] which the server limited to [limit]; [kind] says whether it was written before. */
internal fun <C, X> ClientCore<C, X>.publishOverLimit(
    over: OverLimit,
    limit: Long,
    op: PublishOp,
    kind: Int,
): Failure {
    val why: MqttFailure =
        when (over) {
            OverLimit.MaximumQoS -> QosAboveServerMaximum(op.qos, QoS.entries[limit.toInt()])
            OverLimit.RetainAvailable -> RetainNotAvailable
            OverLimit.MaximumPacketSize ->
                PacketAboveServerMaximum(
                    op.body.size,
                    limit,
                    LinkLimits.payloadRoom(op.body.size, op.body.payloadBytes, limit),
                )
            OverLimit.TopicAliasMaximum -> TopicAliasAboveServerMaximum(op.body.topicAlias, limit.toInt())
            OverLimit.None, OverLimit.WildcardSubscriptions, OverLimit.SharedSubscriptions ->
                throw IllegalStateException("a PUBLISH is never over $over")
        }
    return if (kind == MqttOutcome.RESEND_OVER_LIMIT) PublishNotResent(why) else why
}

/** The failure of a SUBSCRIBE or UNSUBSCRIBE [body] the machine refused for [outcome]: nothing was sent. */
internal fun <C, X> ClientCore<C, X>.listOverLimit(
    outcome: MqttOutcome,
    body: ListBody,
): Failure =
    when (outcome.over) {
        OverLimit.WildcardSubscriptions -> WildcardsNotAvailable
        OverLimit.SharedSubscriptions -> SharedSubscriptionsNotAvailable
        OverLimit.MaximumPacketSize -> PacketAboveServerMaximum(body.size, outcome.limit, 0)
        OverLimit.None, OverLimit.MaximumQoS, OverLimit.RetainAvailable, OverLimit.TopicAliasMaximum ->
            throw IllegalStateException("a subscription is never over ${outcome.over}")
    }

/** The session had no room for [op] though a caller's place was held: the count of places was wrong. [op] is not sent. */
private fun <C, X> ClientCore<C, X>.overfull(op: ClientPublish): PublishAnswer.Over {
    op.waiter = null
    recycle(op)
    return PublishAnswer.NeverLeft(SessionOverfull(settings.limits.maxInFlightOps))
}

internal fun <C, X> ClientCore<C, X>.recycle(op: ClientPublish) {
    uncounted(op, op.generation(), op.countedBytes)
    op.waiter = null
    op.tracker = null
    // A message taken back gave its bytes back when it was taken back: one compare-and-set decides which of the two does.
    if (!op.claimDone()) releaseHeld(op)
    op.heldBytes = 0
    trimOrFree(op)
    owed.release()
    publishes.give(op)
}
