@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.Files
import com.ditchoom.mqtt.connection.ListBody
import com.ditchoom.mqtt.connection.ListOp
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.SessionAtBroker
import com.ditchoom.mqtt.connection.Standing
import com.ditchoom.mqtt.connection.StoredSubscription
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.first
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume

/** A SUBSCRIBE or UNSUBSCRIBE a caller waits for. Its answer holds the caller's place until the caller takes it. */
internal abstract class Awaited(
    core: ClientCore<*, *>,
    body: ListBody,
) : ListOp(core.machines, body) {
    var waiter: CancellableContinuation<CallResult<IntArray>>? = null

    /** The caller left while waiting. Any thread, also before it is in the session's queue. */
    open fun callerLeft() = Unit

    /** It is in the session's queue. On the thread that placed it. */
    open fun submitted() = Unit

    final override fun ended(end: Failure) {
        failed(end)
        answer(CallResult.failed(end), granted = false)
    }

    /** The session ended before this was answered. */
    protected open fun failed(end: Failure) = Unit

    /** Lane: it was not written, for [why], and the session goes on. */
    protected fun notWritten(why: Failure) {
        unasked(why)
        answer(CallResult.failed(why), granted = false)
    }

    /** What [notWritten] undoes. */
    protected open fun unasked(why: Failure) = failed(why)

    protected fun answer(
        result: CallResult<IntArray>,
        granted: Boolean,
    ) {
        val w = waiter ?: return
        waiter = null
        w.resume(result) { _, _, _ -> dropped(granted) }
    }

    /** The caller left before taking the answer, which still holds the caller's place. */
    protected abstract fun dropped(granted: Boolean)
}

/** [route]'s SUBSCRIBE for [key]: [asking] is what readers of the filter wait on. */
internal class AwaitedSubscribe(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val route: Route,
    held: Held,
    private val asking: Stage.Asking,
) : Awaited(core, body) {
    private val key: String = held.key
    private val filed: Files =
        when (route.lasts) {
            ClientCore.Lasts.WithTheSession -> Files.Subscription(StoredSubscription(held.filter, held.qos, held.options, held.id))
            ClientCore.Lasts.WithTheClient -> Files.Nothing
        }

    /** Nothing once the application dropped the filter: this is never written then. */
    override val files: Files get() =
        if (core.book
                .snapshot()
                .find(key)
                .stage === asking
        ) {
            filed
        } else {
            Files.Nothing
        }

    private enum class Caller { Waits, Left }

    private enum class Queue { NotYet, In }

    @Volatile private var caller = Caller.Waits

    @Volatile private var queue = Queue.NotYet

    // Each writes its own word first and then reads the other's: the second of the two tells the lane, which may only give up what the
    // session has in its queue.
    override fun callerLeft() {
        core.callerLeft(route)
        caller = Caller.Left
        if (queue == Queue.In) core.subscriberLeft(this)
    }

    override fun submitted() {
        queue = Queue.In
        if (caller == Caller.Left) core.subscriberLeft(this)
    }

    /** Lane: given up before any link ran it ([ClientCore.giveUpUnread] settled its filter): what is left is what its waiter held. */
    override fun cancelled(now: Nanos) {
        waiter = null
        asking.ask.complete(AskResult.Withdrawn)
        core.sweep()
        core.placeGivenUp()
    }

    override fun standing(broker: SessionAtBroker): Standing = core.subscribeStanding(key, asking, sent, broker)

    override fun settled(outcome: OpResult) {
        if (MqttOutcome.of(outcome).kind == MqttOutcome.WITHDRAWN) {
            // Never written (again): the filter is dropped or taken back. The caller left, and its place goes back as any dropped answer's.
            asking.ask.complete(AskResult.Withdrawn)
            // The lane has this SUBSCRIBE in hand: it matches nothing, so the filter bytes of the readers that left go back now.
            core.sweep()
            answer(CallResult.failed(End.WeFinished), granted = false)
            return
        }
        val o = MqttOutcome.of(outcome)
        if (o.refusedByLimits) return notWritten(core.listOverLimit(o, body))
        if (o.kind == MqttOutcome.NOT_STORED) return notWritten(notStored())
        val granted = core.asked(key, asking, codes.firstOrNull() ?: 0)
        answer(CallResult.ok(codes), granted)
    }

    override fun failed(end: Failure) = core.askFailed(key, asking, end)

    override fun unasked(why: Failure) = core.notAsked(key, asking, why)

    override fun dropped(granted: Boolean) = core.answerDropped(route, granted)
}

/** The UNSUBSCRIBE a reader that left last waits for. */
internal class AwaitedUnsubscribe(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val key: String,
    private val leaving: Stage.Leaving,
) : Awaited(core, body) {
    // The lane has the UNSUBSCRIBE in hand: no snapshot of the lane's holds the reader's filter bytes any more.
    override fun ran() = core.sweep()

    override fun settled(outcome: OpResult) {
        val o = MqttOutcome.of(outcome)
        if (o.refusedByLimits) return notWritten(core.listOverLimit(o, body))
        if (!isRefused) core.machines.unsubscribed(key)
        core.leftBroker(key, leaving)
        answer(CallResult.ok(codes), granted = false)
    }

    override fun failed(end: Failure) = core.leftBroker(key, leaving)

    override fun dropped(granted: Boolean) = core.releasePlace()
}

/** The UNSUBSCRIBE for a filter nobody reads, on a caller's place that goes back when it is over. */
internal class TakeBack(
    private val core: ClientCore<*, *>,
    body: ListBody,
    val key: String,
    val leaving: Stage.Leaving,
) : ListOp(core.machines, body) {
    // The lane has the UNSUBSCRIBE in hand: no snapshot of the lane's holds the leavers' filter bytes any more.
    override fun ran() = core.sweep()

    override fun settled(outcome: OpResult) {
        // The server still holds what it did not let go of: its record stays, and so does what a drop owes, for the next run.
        if (!MqttOutcome.of(outcome).refusedByLimits && !isRefused) core.machines.unsubscribed(key)
        over()
    }

    override fun ended(end: Failure) = over()

    private fun over() {
        core.leftBroker(key, leaving)
        core.releasePlace()
    }
}

/** The lane's own SUBSCRIBE of [key] for a fresh session; the filters in [rest] are asked for after it. */
internal class Resubscribing(
    private val core: ClientCore<*, *>,
    body: ListBody,
    private val key: String,
    private val asking: Stage.Asking,
    private val rest: List<String>,
) : ListOp(core.machines, body) {
    override val turn: Turn get() = core.turnOf(key)

    override fun standing(broker: SessionAtBroker): Standing = core.subscribeStanding(key, asking, sent, broker)

    override fun settled(outcome: OpResult) {
        val o = MqttOutcome.of(outcome)
        if (o.kind == MqttOutcome.WITHDRAWN) {
            asking.ask.complete(AskResult.Withdrawn)
            core.sweep()
            core.askedAgain(rest)
            return
        }
        if (o.refusedByLimits) {
            core.notAsked(key, asking, core.listOverLimit(o, body))
        } else {
            core.asked(key, asking, codes.firstOrNull() ?: 0)
            core.takeBackIfOrphaned(key, Place.Wanted)
        }
        core.askedAgain(rest)
    }

    override fun ended(end: Failure) {
        asking.ask.complete(AskResult.Failed(end))
    }
}
