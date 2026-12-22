@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.v5.ReasonCode
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test

/** The real open request in the real table, its question in a queue that lets it be taken back until the lane writes it. */
internal abstract class OpenRequestModel {
    protected class Queue : Retractable {
        val word = AtomicInt(WAITING)

        override fun takeBack(generation: Long): Retraction =
            if (word.compareAndSet(WAITING, TAKEN)) Retraction.TakenBack else Retraction.TooLate
    }

    protected val table = OpenRequests()
    protected val request = OpenRequest(1, QoS.AtLeastOnce, { "response" }, table).also { table.add(it) }
    protected val queue = Queue()
    private val ends = AtomicInt(0)

    protected fun placed() = request.placed(queue, 0)

    protected fun written() {
        if (queue.word.compareAndSet(WAITING, WRITTEN)) request.moved(PublishState.Open.Written)
    }

    protected fun acked() = request.moved(PublishState.Ended.Acked(AckReason.given(ReasonCode.Success)))

    protected fun countEnd(ended: Boolean): Boolean {
        if (ended) ends.addAndFetch(1)
        return ended
    }

    protected fun endedAs(): String =
        when (val s = request.state.value) {
            is RequestState.Open -> "open"
            is RequestState.Ended ->
                when (s.result) {
                    is RequestResult.Response -> "response"
                    is RequestResult.NoResponse -> "no response"
                    is RequestResult.NotSent -> "not sent"
                    else -> "${s.result}"
                }
        }

    protected fun checkEnds() = check(ends.load() <= 1) { "ended ${ends.load()} times" }

    protected fun checkClosed() {
        checkEnds()
        check((table.count() == 0) == request.isOver) { "${table.count()} listed, ${endedAs()}" }
    }

    protected companion object {
        const val WAITING = 0
        const val WRITTEN = 1
        const val TAKEN = 2
    }
}

/** A confirmed question: its response, its caller leaving and the loss of the session at the same moment. It ends once at most, and nothing stays listed. */
internal class AnswerCancelSessionLostModel : OpenRequestModel() {
    init {
        placed()
        written()
        acked()
    }

    @Operation(nonParallelGroup = "reader", runOnce = true)
    fun respond(): Boolean = countEnd(request.respondedWith(ReadBuffer.EMPTY_BUFFER))

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun cancel() = request.forget()

    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun sessionLost(): String {
        request.sessionLost()
        return endedAs()
    }

    @Validate
    fun oneEndAndNothingLeft() {
        checkEnds()
        check(table.count() == 0 || !request.isOver) { "over, and still listed" }
    }
}

/** A question that is not placed yet: the caller takes it back while it is placed. Either it is not sent, or it is too late to say so. */
internal class TakeBackWhilePlacedModel : OpenRequestModel() {
    @Volatile private var inQueue = false

    @Volatile private var takenBack = false

    @Operation(nonParallelGroup = "placer", runOnce = true)
    fun place(): Boolean = placed().also { inQueue = it }

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun takeBack(): Retraction = request.takeBack().also { takenBack = it == Retraction.TakenBack }

    @Validate
    fun aTakenBackQuestionIsNotInTheQueueOrIsTakenOutOfIt() {
        checkEnds()
        check(!(inQueue && takenBack) || queue.word.load() == TAKEN) { "taken back, and still waiting to be written" }
    }
}

/** The server refuses the reply topic while it confirms the question: whichever comes last ends the request, so nobody waits for a response that cannot come. */
internal class RefusedReplyTopicModel : OpenRequestModel() {
    init {
        placed()
        written()
    }

    @Volatile private var confirmed = false

    @Volatile private var refused = false

    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun ack() {
        acked()
        confirmed = true
    }

    @Operation(nonParallelGroup = "reader", runOnce = true)
    fun refuse() {
        request.unheard(SessionDiscarded)
        refused = true
    }

    @Validate
    fun nobodyWaitsForNothing() {
        checkClosed()
        check(!(confirmed && refused) || request.isOver) { "confirmed, no reply topic, and still open" }
    }
}

class OpenRequestLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(4)
            .invocationsPerIteration(3_000)

    @Test
    fun answerCancelAndSessionLostEndARequestExactlyOnce() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(AnswerCancelSessionLostModel::respond) }
                    thread { actor(AnswerCancelSessionLostModel::cancel) }
                    thread { actor(AnswerCancelSessionLostModel::sessionLost) }
                }
            }.check(AnswerCancelSessionLostModel::class.java)

    @Test
    fun aQuestionIsPlacedOrTakenBackNeverBoth() =
        options()
            .threads(2)
            .addCustomScenario {
                parallel {
                    thread { actor(TakeBackWhilePlacedModel::place) }
                    thread { actor(TakeBackWhilePlacedModel::takeBack) }
                }
            }.check(TakeBackWhilePlacedModel::class.java)

    @Test
    fun aRefusedReplyTopicEndsAQuestionConfirmedAtTheSameMoment() =
        options()
            .threads(2)
            .addCustomScenario {
                parallel {
                    thread { actor(RefusedReplyTopicModel::ack) }
                    thread { actor(RefusedReplyTopicModel::refuse) }
                }
            }.check(RefusedReplyTopicModel::class.java)
}
