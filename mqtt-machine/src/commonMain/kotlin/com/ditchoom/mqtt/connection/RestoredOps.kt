@file:OptIn(InternalBufferApi::class, MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.AckReason
import com.ditchoom.mqtt.client.Cancellation
import com.ditchoom.mqtt.client.OutgoingOp
import com.ditchoom.mqtt.client.OutgoingState
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.client.PublishState
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settlement
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** What an earlier process left of its own messages: nobody waits for it, and it keeps the packet identifier it had. */
internal sealed class RestoredOp(
    machines: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
) : PublishOp(machines, body, qos)

/** The identifier of a QoS 2 question of an earlier process: PUBREL makes the server let go of it, whether it had the question or not. */
internal class RestoredIdentifier(
    machines: MqttMachines<*>,
) : RestoredOp(machines, NoBody, QoS.ExactlyOnce) {
    init {
        stage = Stage.Released
        keeps = Keeps.Identifier
    }

    override fun settled(outcome: OpResult) = machines.inbound.restoredIsOver()

    override fun ended(end: Failure) = Unit

    /** Never written: only its PUBREL is. */
    private object NoBody : PublishBody {
        override val size: Int get() = 0
        override val payloadBytes: Int get() = 0
        override val retain: Retain get() = Retain.NotRetained
        override val topicAlias: Int get() = 0
        override val lifetime: Lifetime get() = Lifetime.Forever

        override fun remaining(seconds: Long) = Unit

        override fun write(
            out: WriteBuffer,
            delivery: Delivery,
        ) = Unit
    }
}

/** A message of ours that an earlier process left in the store. */
internal class RestoredPublish(
    machines: MqttMachines<*>,
    private val stored: StoredPublish,
    qos: QoS,
    /** How long it was in the store before this process. */
    private val age: Duration,
) : RestoredOp(machines, stored, qos),
    OutgoingOp {
    /** Its Message Expiry Interval went on while no process ran. */
    fun placedBefore(now: Nanos) {
        placedAt = now.raw - age.inWholeNanoseconds
    }

    /** The topic it is published to. */
    val topic: TopicName = machines.topicOf(stored.packet)

    // A QoS 2 message a link's limits refuse keeps its identifier and is told now ([Stage.Held]); its end later says nothing new.
    override fun milestone(outcome: MqttOutcome) {
        if (outcome.kind == MqttOutcome.RESEND_OVER_LIMIT) machines.inbound.restoredEnded(this, outcome)
    }

    override fun settled(outcome: OpResult) {
        val how = MqttOutcome.of(outcome)
        // Taken back by the application, which knows; or the server has it, and a later run finishes it.
        val isNews = how.kind != MqttOutcome.NOT_SENT_TAKEN_BACK && !(how.kind == MqttOutcome.STILL_STORED && stage == Stage.Released)
        if (stage != Stage.Held && isNews) machines.inbound.restoredEnded(this, how)
        val _ = claimDone()
        machines.inbound.restoredIsOver()
    }

    override fun ended(end: Failure) {
        val _ = claimDone()
    }

    override fun givenUp() = machines.inbound.restoredIsGivenUp()

    override fun left(outcome: MqttOutcome) {
        if (outcome.kind != MqttOutcome.NOT_SENT_TAKEN_BACK) machines.inbound.restoredEnded(this, outcome)
    }

    override fun released() = stored.free()

    /** The session never ran, and never will. */
    fun letGo() = stored.free()

    // ── in the list of outgoing messages ────────────────────────────────────────────────────────────────────────────

    /** Whether it still counts as outgoing: until it is over or taken back. */
    val isListed: Boolean get() = !claimOver(claimWord())

    override fun outgoingState(generation: Long): OutgoingState {
        val word = claimWord()
        if (claimOver(word)) return OutgoingState.Over
        return OutgoingState.Open(
            when (stage) {
                Stage.Queued -> if (claimWriting(word)) PublishState.Open.Sending else PublishState.Open.Queued
                Stage.Sent, Stage.Held -> PublishState.Open.Sent
                Stage.Released -> PublishState.Open.Acked(AckReason.NoCode)
            },
        )
    }

    override fun cancel(generation: Long): Cancellation {
        if (!claimForTakeBack(generation)) return Cancellation.TooLate
        val session = machines.session
        if (session.cancelQueued(seq) != QueuedCancel.Cancelled) {
            machines.sends.lookAgain()
            session.laneWake.wake()
        }
        return Cancellation.Cancelled
    }

    override fun <R> viewed(
        generation: Long,
        length: Int,
        gone: () -> R,
        block: (ReadBuffer) -> R,
    ): R = if (isListed) stored.payload(gone, block) else gone()
}
