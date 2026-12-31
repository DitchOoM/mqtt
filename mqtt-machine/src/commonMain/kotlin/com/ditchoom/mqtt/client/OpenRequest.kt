package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.atomics.AtomicReference

/**
 * One request that waits for its response. What happens to it comes from three places at once: the question's publish on the lane
 * ([moved]), the reply subscription's reader ([respondedWith]) and its caller ([cancel], [forget]). One compare-and-set on [state] decides:
 * the first end stands, and it leaves [table] with it.
 */
internal class OpenRequest<T>(
    /** The second half of its Correlation Data: no other request of this client ever has it. */
    val number: Long,
    val qos: QoS,
    decode: (ReadBuffer) -> T,
    private val table: OpenRequests,
) : PublishTracker,
    PlacementClaim {
    private val shown = MutableStateFlow<RequestState<T>>(RequestState.Open.Queued)
    val state: StateFlow<RequestState<T>> get() = shown

    /** The question on its way to the queue, or in it. */
    private sealed interface Question {
        object Unplaced : Question

        class Placed(
            val from: Retractable,
            val generation: Long,
        ) : Question

        object GivenUp : Question
    }

    private val question = AtomicReference<Question>(Question.Unplaced)

    /** Whether a response can still reach us: until the server refuses the reply topic. */
    private sealed interface Hearing {
        object Subscribed : Hearing

        class Lost(
            val why: Failure,
        ) : Hearing
    }

    private val hearing = AtomicReference<Hearing>(Hearing.Subscribed)

    /** What turns a response into a [T]; dropped when nobody waits, so a question still in the queue holds nothing of its caller. */
    private sealed interface Decoder<out T> {
        class Decode<out T>(
            val decode: (ReadBuffer) -> T,
        ) : Decoder<T>

        object Dropped : Decoder<Nothing>
    }

    private val decoder = AtomicReference<Decoder<T>>(Decoder.Decode(decode))

    /** The coroutine that places the question of a handle, for [cancel] to end it. */
    private sealed interface Placing {
        object ByCaller : Placing

        class By(
            val job: Job,
        ) : Placing
    }

    private val placing = AtomicReference<Placing>(Placing.ByCaller)

    val isOver: Boolean get() = shown.value is RequestState.Ended

    /** [job] places this one's question. */
    fun placedBy(job: Job) {
        placing.store(Placing.By(job))
        if (question.load() === Question.GivenUp) job.cancel()
    }

    /** The question is about to be placed as use [generation] of [from]: false when it was given up before. */
    override fun placed(
        from: Retractable,
        generation: Long,
    ): Boolean = question.compareAndSet(Question.Unplaced, Question.Placed(from, generation))

    /** Ends it with [result] unless it is over. Whether this ended it. */
    fun end(result: RequestResult<T>): Boolean {
        val over = RequestState.Ended(result)
        while (true) {
            val now = shown.value
            if (now is RequestState.Ended) return false
            if (shown.compareAndSet(now, over)) break
        }
        letGo()
        return true
    }

    /** Its caller waits no more: a response is a stray one from here on. The question, once placed, goes on. */
    fun forget() = letGo()

    /** Whether somebody still waits for its response: false from its end, or its caller's leaving, on. */
    val isListed: Boolean get() = decoder.load() !is Decoder.Dropped

    private fun letGo() {
        decoder.store(Decoder.Dropped)
        table.ended(this)
    }

    private fun progress(to: RequestState.Open) {
        while (true) {
            val now = shown.value
            if (now !is RequestState.Open || rank(now) >= rank(to)) return
            if (shown.compareAndSet(now, to)) return
        }
    }

    override fun moved(to: PublishState) {
        when (to) {
            PublishState.Open.Queued -> Unit
            PublishState.Open.Sending -> progress(RequestState.Open.Sending)
            PublishState.Open.Sent -> {
                progress(RequestState.Open.Sent)
                endIfUnheard()
            }
            is PublishState.Open.Acked -> acked(to.reason)
            is PublishState.Ended.Acked -> acked(to.reason)
            is PublishState.Ended.Completed -> acked(to.reason)
            is PublishState.Ended.NotCompleted -> end(RequestResult.noResponse(to.why))
            is PublishState.Ended.Failed -> failed(to.result)
        }
    }

    private fun acked(reason: AckReason) {
        // §3.4.2.1, §3.5.2.1: the server MAY say it. Only when it does is it known that no response can come.
        if (reason is AckReason.Given && reason.code.wire == NO_MATCHING_SUBSCRIBERS) {
            end(RequestResult.NoMatchingSubscribers)
            return
        }
        progress(RequestState.Open.Acked(reason))
        endIfUnheard()
    }

    private fun failed(how: PublishResult.Unacked) {
        when (how) {
            is PublishResult.SentNoAck -> end(RequestResult.sentNoAck(how.why))
            is PublishResult.QueuedInStore -> throw IllegalStateException(
                "a question is not kept beyond its client, so it is not in the store",
            )
            is PublishResult.Failed -> {
                val why = how.why
                val h = hearing.load()
                // We cancelled the question ourselves, because its response could not have reached us.
                end(
                    when {
                        why is PublishRefused -> RequestResult.refused(why.code)
                        why === PublishCancelled && h is Hearing.Lost -> RequestResult.notSent(h.why)
                        else -> RequestResult.notSent(why)
                    },
                )
            }
        }
    }

    /** Whether nothing but a response can end it: the question is with the broker, or (QoS 0) on its way there. */
    private fun waitsForResponse(): Boolean =
        when (val s = shown.value) {
            is RequestState.Open.Acked -> true
            RequestState.Open.Sent -> qos == QoS.AtMostOnce
            RequestState.Open.Queued, RequestState.Open.Sending, is RequestState.Ended -> false
        }

    /** The session that held the reply subscription is gone at the broker, and a response sent to it with it. Lane. */
    fun sessionLost() {
        if (waitsForResponse()) end(RequestResult.noResponse(SessionDiscarded))
    }

    /** The server refuses the reply topic now ([why]): no response will reach us. A question that was not written is not sent. */
    fun unheard(why: Failure) {
        hearing.store(Hearing.Lost(why))
        if (giveUp()) end(RequestResult.notSent(why)) else withdraw()
        endIfUnheard()
    }

    // A move of the question and the loss of the reply topic each write their own word first and then read the other's: one of them sees both.
    private fun endIfUnheard() {
        val h = hearing.load()
        if (h is Hearing.Lost && waitsForResponse()) end(RequestResult.noResponse(h.why))
    }

    /** The client is over with [last]. What the publish of the question said about that came before. */
    fun clientOver(last: End) {
        when (shown.value) {
            is RequestState.Ended -> Unit
            RequestState.Open.Queued -> {
                giveUp()
                end(RequestResult.notSent(last))
            }
            RequestState.Open.Sending -> end(RequestResult.sentNoAck(last))
            RequestState.Open.Sent ->
                end(if (qos == QoS.AtMostOnce) RequestResult.noResponse(last) else RequestResult.sentNoAck(last))
            is RequestState.Open.Acked -> end(RequestResult.noResponse(last))
        }
    }

    private fun giveUp(): Boolean {
        if (!question.compareAndSet(Question.Unplaced, Question.GivenUp)) return false
        val p = placing.load()
        if (p is Placing.By) p.job.cancel()
        return true
    }

    fun cancel(): Cancellation {
        if (giveUp()) return if (end(RequestResult.notSent(PublishCancelled))) Cancellation.Cancelled else Cancellation.TooLate
        return withdraw()
    }

    /** Takes the question out of the queue, if it is in it and nothing of it was written. */
    private fun withdraw(): Cancellation =
        when (val q = question.load()) {
            is Question.Placed -> q.from.cancel(q.generation)
            Question.Unplaced, Question.GivenUp -> Cancellation.TooLate
        }

    /** A response with its Correlation Data came, carrying [payload]. Whether it ended this request; otherwise it is a stray one. */
    fun respondedWith(payload: ReadBuffer): Boolean {
        val d = decoder.load()
        if (d !is Decoder.Decode) return false
        val result: RequestResult<T> =
            try {
                RequestResult.response(d.decode(payload))
            } catch (thrown: Throwable) {
                Unreadable.of(UndecodablePayload(thrown), payload).let { RequestResult.unreadable(it.why, it.bytes, it.size) }
            }
        return end(result)
    }

    private companion object {
        const val NO_MATCHING_SUBSCRIBERS = 0x10L

        fun rank(s: RequestState.Open): Int =
            when (s) {
                RequestState.Open.Queued -> 0
                RequestState.Open.Sending -> 1
                RequestState.Open.Sent -> 2
                is RequestState.Open.Acked -> 3
            }
    }
}

/**
 * The open requests of one client by their number. Lock-free: a fixed number of rows, each an immutable chain replaced by compare-and-set.
 * One that ends is marked and skipped from then on; its row is rebuilt when half of it has ended, so each costs a constant share of
 * that, however many are open. A row of one is emptied at once.
 */
internal class OpenRequests {
    private sealed interface Chain {
        object Empty : Chain

        class Link(
            val request: OpenRequest<*>,
            val next: Chain,
        ) : Chain
    }

    /** [ended] of the [size] requests in [chain] have ended, as far as was counted: only when to rebuild depends on it. */
    private class Row(
        val chain: Chain,
        val size: Int,
        val ended: Int,
    )

    private val rows = Array(ROWS) { AtomicReference(NOTHING) }

    private fun row(number: Long) = rows[(number and (ROWS - 1).toLong()).toInt()]

    fun add(request: OpenRequest<*>) {
        val row = row(request.number)
        while (true) {
            val now = row.load()
            if (row.compareAndSet(now, Row(Chain.Link(request, now.chain), now.size + 1, now.ended))) break
        }
        // It ended before it was here to be counted.
        if (!request.isListed) ended(request)
    }

    /** [request] is over or forgotten, and says so itself ([OpenRequest.isListed]). */
    fun ended(request: OpenRequest<*>) {
        val row = row(request.number)
        while (true) {
            val now = row.load()
            val ended = now.ended + 1
            val next = if (ended * 2 >= now.size) kept(now.chain) { it.isListed } else Row(now.chain, now.size, ended)
            if (row.compareAndSet(now, next)) return
        }
    }

    /** Takes [request], which goes on, out of the table again: it was listed too early. */
    fun unlist(request: OpenRequest<*>) {
        val row = row(request.number)
        while (true) {
            val now = row.load()
            if (row.compareAndSet(now, kept(now.chain) { it !== request && it.isListed })) return
        }
    }

    private inline fun kept(
        chain: Chain,
        keep: (OpenRequest<*>) -> Boolean,
    ): Row {
        var out: Chain = Chain.Empty
        var size = 0
        var c = chain
        while (c is Chain.Link) {
            if (keep(c.request)) {
                out = Chain.Link(c.request, out)
                size++
            }
            c = c.next
        }
        return if (size == 0) NOTHING else Row(out, size, 0)
    }

    /** Runs [found] with the open request numbered [number], or answers false when there is none. */
    fun find(
        number: Long,
        found: (OpenRequest<*>) -> Boolean,
    ): Boolean {
        var c = row(number).load().chain
        while (c is Chain.Link) {
            if (c.request.number == number) return c.request.isListed && found(c.request)
            c = c.next
        }
        return false
    }

    fun each(block: (OpenRequest<*>) -> Unit) {
        for (row in rows) {
            var c = row.load().chain
            while (c is Chain.Link) {
                if (c.request.isListed) block(c.request)
                c = c.next
            }
        }
    }

    /** How many are open now. */
    fun count(): Int {
        var n = 0
        each { n++ }
        return n
    }

    private companion object {
        const val ROWS = 64
        val NOTHING = Row(Chain.Empty, 0, 0)
    }
}
