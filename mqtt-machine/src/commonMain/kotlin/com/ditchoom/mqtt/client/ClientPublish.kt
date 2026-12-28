@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.HeadedBody
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.PublishOp
import com.ditchoom.mqtt.connection.Recording
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.first
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.resume

/** A pooled PUBLISH: resumes its waiter at the milestone asked for, moves its handle, goes back to the pool when settled. */
internal class ClientPublish(
    private val core: ClientCore<*, *>,
) : PublishOp(core.machines, core.newBody(), QoS.AtMostOnce),
    Pooled,
    Listed,
    OutgoingOp {
    override var nextFree: Pooled? = null

    @Volatile override var olderMade: Listed? = null
    override var isRetired: Retirement = Retirement.InUse

    /** What a question's PUBLISH carries, made once for each operation and used again by its next question ([RequestDesk]). */
    val question = QuestionProperties()
    override val inPool = AtomicInt(0)
    var waiter: CancellableContinuation<PublishAnswer>? = null
    var until: Until = Until.Written

    /** PUBREC's answer once it came (QoS 2): what the broker said when it had the message. Shared. */
    var pubRec: PublishState.Open.Acked = core.answers.openAcked(0)
    var tracker: PublishTracker? = null

    /** The queue's own bytes of this message: its caller's buffer is not read after the publish was placed. */
    val owned = OwnedBytes(core.memory)

    /** The topic of this use, for the outgoing list. */
    var topic: TopicName = TopicName.of("-")

    /** The generation of the use that is placed in the queue (set once its fields are final); older until then. */
    @Volatile var visibleGeneration: Long = -1

    /** The generation of the use that is counted in the outgoing totals; [NOT_COUNTED] when none is. */
    val countedUse = AtomicLong(NOT_COUNTED)
    var countedBytes: Long = 0

    /** Whether use [generation] is this operation's current one and not over. Its first write does not change that. */
    fun isUnfinished(generation: Long): Boolean {
        val word = claimWord()
        return word ushr 2 == generation && !claimOver(word)
    }

    /** Where this use is now, for a handle that names its [generation]: never another use's. */
    override fun outgoingState(generation: Long): OutgoingState {
        val word = claimWord()
        if (word ushr 2 != generation || claimOver(word)) return OutgoingState.Over
        val state: PublishState.Open =
            when (stage) {
                Stage.Queued -> if (claimWriting(word)) PublishState.Open.Sending else PublishState.Open.Queued
                Stage.Sent, Stage.Held -> PublishState.Open.Written
                Stage.Released -> pubRec
            }
        return if (isUnfinished(generation)) OutgoingState.Open(state) else OutgoingState.Over
    }

    /** [block] over a copy of the payload of use [generation] ([length] bytes), or [gone] when that use is not the one in the memory. */
    override fun <R> viewed(
        generation: Long,
        length: Int,
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R {
        // One of the two blocks runs, never both: the copy is checked against the use before and after it is made, and from then on it
        // is the block's own memory, so what happens to the message meanwhile does not change what the block sees.
        val copy: ReadBuffer
        owned.pin()
        try {
            if (!isUnfinished(generation)) return gone()
            copy = owned.copyOut(length)
            if (!isUnfinished(generation)) return gone()
        } finally {
            owned.unpin()
        }
        return block(copy)
    }

    /** What this message is counted for against the queue's bytes; 0 once given back. */
    @Volatile var heldBytes: Long = 0

    override fun ran() {
        tracker?.moved(PublishState.Open.Sending)
    }

    /** Whether the store keeps this use's message. */
    private val mayComeBack: Boolean get() = core.machines.keepsMessages && keeps == Keeps.Message

    override fun takeBack(generation: Long): Retraction {
        // Read before deciding: once this use is taken back the session may recycle the op at once.
        val bytes = heldBytes
        val handle = tracker
        val mayComeBack = mayComeBack
        if (!claimForTakeBack(generation)) return Retraction.TooLate
        core.uncounted(this, generation, bytes)
        core.giveBytes(bytes)
        // When the store keeps it, only the lane knows that the message cannot come back ([left]).
        if (!mayComeBack) handle?.moved(PublishState.Ended.Failed(PublishResult.NotSent(PublishTakenBack)))
        core.letGo(this, generation)
        return Retraction.TakenBack
    }

    override fun packet(memory: BufferFactory): ByteSegments {
        val body = body
        // A question's payload was copied before its topic was known, with no room before it.
        return if (body is HeadedBody &&
            owned.hasRoomBefore(body)
        ) {
            owned.packet(body, delivery(redelivery = false))
        } else {
            super.packet(memory)
        }
    }

    override fun packetClosed() = owned.packetClosed()

    override fun givenUp() = core.retire(this)

    override fun left(outcome: MqttOutcome) {
        // Told by [takeBack] already.
        if (!mayComeBack) tracker = null
        tell(outcome)
        if (isRetired == Retirement.InUse) core.recycle(this)
    }

    override fun milestone(outcome: MqttOutcome) {
        if (outcome.kind == MqttOutcome.RESEND_OVER_LIMIT) {
            // A QoS 2 message the new link will not take again: its caller is told now; the session keeps the op (and its packet
            // identifier, which the broker may hold) until it can be sure the broker does not.
            val over = PublishAnswer.MayHaveArrived(core.publishOverLimit(outcome.over, outcome.limit, this, outcome.kind))
            tracker?.moved(PublishState.Ended.Failed(over.unacked()))
            answer(over)
            return
        }
        if (outcome.kind == MqttOutcome.EXPIRED_AFTER_WRITE) {
            // Its caller is told now. The session sends it once more if the broker kept the session, and nobody follows that.
            val over = PublishAnswer.MayHaveArrived(MessageExpired)
            tracker?.moved(PublishState.Ended.Failed(over.unacked()))
            tracker = null
            answer(over)
            return
        }
        if (outcome.kind == MqttOutcome.WRITTEN) {
            tracker?.moved(PublishState.Open.Written)
            if (until === Until.Written) answer(PublishAnswer.Written)
            return
        }
        // PUBREC: the broker has the message. PUBREL and PUBCOMP are the client's to finish.
        pubRec = core.answers.openAcked(outcome.reason)
        tracker?.moved(pubRec)
        if (until === Until.Answered) answer(core.answers.acked(outcome.reason))
    }

    override fun settled(outcome: OpResult) {
        if (stage == Stage.Held) {
            // Its caller heard of the refusal when the link refused it; this is the session letting go of the identifier.
            core.recycle(this)
            return
        }
        tell(MqttOutcome.of(outcome))
        core.recycle(this)
    }

    private fun tell(o: MqttOutcome) {
        // After PUBREC the caller was answered Acked: an end without PUBCOMP is "not completed", not a failure to publish.
        val acked = qos == QoS.ExactlyOnce && stage == Stage.Released
        val over = core.overOf(this, o)
        when {
            over == null -> {
                tracker?.moved(
                    when (o.kind) {
                        MqttOutcome.WRITTEN -> PublishState.Open.Written
                        MqttOutcome.ACKED -> core.answers.endedAcked(o.reason)
                        else -> core.answers.completed(pubRec)
                    },
                )
                answer(if (o.kind == MqttOutcome.WRITTEN) PublishAnswer.Written else core.answers.acked(o.reason))
            }
            acked -> {
                tracker?.moved(PublishState.Ended.NotCompleted(pubRec.reason, over.why()))
                // The caller of a default-wait publish was answered at PUBREC already.
                answer(over)
            }
            else -> {
                tracker?.moved(PublishState.Ended.Failed(over.unacked()))
                answer(over)
            }
        }
    }

    override fun ended(end: Failure) {
        // Its caller is told once it is known whether the store let go of it ([left]).
        if (recording is Recording.Leaving) return
        // The session ended: a message never written is not sent, unless a later session finds it in the store; one written to a link
        // that is gone may have arrived.
        val over: PublishAnswer.Over =
            when {
                stage != Stage.Queued -> PublishAnswer.MayHaveArrived(end)
                isInStore -> PublishAnswer.InTheStore(end)
                else -> PublishAnswer.NeverLeft(end)
            }
        tracker?.moved(
            if (qos == QoS.ExactlyOnce && stage == Stage.Released) {
                PublishState.Ended.NotCompleted(pubRec.reason, end)
            } else {
                PublishState.Ended.Failed(over.unacked())
            },
        )
        answer(over)
        core.recycle(this)
    }

    private fun answer(result: PublishAnswer) {
        val w = waiter ?: return
        waiter = null
        w.resume(result)
    }

    companion object {
        const val NOT_COUNTED = -1L
    }
}
