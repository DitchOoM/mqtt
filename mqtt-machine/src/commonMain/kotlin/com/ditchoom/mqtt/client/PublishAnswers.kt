@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

/** What a handle that refused its publish at once takes back: nothing. */
internal object NothingToTakeBack : Retractable {
    override fun cancel(generation: Long): Cancellation = Cancellation.TooLate
}

/**
 * The answers of a version's publishes, shared per success code (the version's [com.ditchoom.mqtt.connection.Reasons.successes]):
 * answering allocates nothing. Any other success-range byte allocates its answer; that is the rare path.
 */
internal class PublishAnswers(
    private val reasons: com.ditchoom.mqtt.connection.Reasons,
) {
    private val codes = reasons.successes
    private val ackReasons: Array<AckReason> = Array(codes.size) { reasons.ackReason(codes[it]) }
    private val answers: Array<PublishAnswer.Acked> = Array(codes.size) { PublishAnswer.Acked(PublishResult.Acked(ackReasons[it])) }
    private val open: Array<PublishState.Open.Acked> = Array(codes.size) { PublishState.Open.Acked(ackReasons[it]) }
    private val ended: Array<PublishState.Ended.Acked> = Array(codes.size) { PublishState.Ended.Acked(ackReasons[it]) }

    private fun index(raw: Int): Int {
        for (i in codes.indices) if (codes[i].wire == raw.toLong()) return i
        return -1
    }

    private fun reasonOf(raw: Int): AckReason = reasons.ackReason(reasons.answered(raw))

    fun acked(raw: Int): PublishAnswer.Acked {
        val i = index(raw)
        return if (i >= 0) answers[i] else PublishAnswer.Acked(PublishResult.Acked(reasonOf(raw)))
    }

    fun openAcked(raw: Int): PublishState.Open.Acked {
        val i = index(raw)
        return if (i >= 0) open[i] else PublishState.Open.Acked(reasonOf(raw))
    }

    fun endedAcked(raw: Int): PublishState.Ended.Acked {
        val i = index(raw)
        return if (i >= 0) ended[i] else PublishState.Ended.Acked(reasonOf(raw))
    }

    fun completed(pubRec: PublishState.Open.Acked): PublishState.Ended.Completed = PublishState.Ended.Completed(pubRec.reason)
}
