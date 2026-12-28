@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.MostUnread
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.PeerRules
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration

/**
 * Where inbound PUBLISHes go. Called on the lane: queue the message for the handler and return; never block, never run
 * user code here. Whoever takes a [Kept] releases it once.
 */
internal interface Inbound {
    /**
     * A QoS 0 PUBLISH, whole, at the start of [kept], with its [topic] and the Subscription Identifiers it [carries] (valid
     * for this call only). Nothing is acknowledged.
     */
    fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    )

    /**
     * A QoS 1/2 PUBLISH, whole, at the start of [kept], with its [topic] and the Subscription Identifiers it [carries] (valid
     * for this call only), holding place [seq]. Its acknowledgement leaves
     * after [Places.settle] and every earlier place's, in arrival order. [Reception.Waits] only for a session with a store: then
     * [kept] stays the caller's, who offers it again when [readersChanged].
     */
    fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        from: From,
    ): Reception

    /** A copy of the packet that holds place [seq], unless its handler is done with it. */
    fun packetOf(seq: Seq): PacketCopy = PacketCopy.Gone

    /** Whether something that waits may be taken now: a subscription came, began to read, or has room again. */
    fun readersChanged(): Boolean = false

    /** What waits is offered again from here on, oldest first. */
    fun handingOver() = Unit

    /** [kept] goes on waiting: what comes after it for the same readers does too. True when it has readers. */
    fun holdBack(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = true

    /**
     * The readers [kept] waits for, as [Readers] of the table [tableChanged] watches: the ones it must go to once each has room, and
     * behind which it waits for each of them. [Readers.None] for one that has no reader in the table (an earlier process' reader that has
     * not come), or whose readers cannot be told apart ([Readers.MAX] and more): it is looked at again only when the table changed.
     */
    fun readersOf(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Readers = Readers.None

    /** Whether the readers' table is not the one what waits was offered to last: every message that waits is looked at again. */
    fun tableChanged(): Boolean = true

    /**
     * Of [wanted], the readers that could take a message now: they have room and began to read. A reader of [wanted] that has no room
     * is asked to wake the lane when it has.
     */
    fun readersWithRoom(wanted: Readers): Readers = Readers.None

    /** Whether somebody reads the topic of [kept] now. */
    fun isRead(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = true

    /** Every one of [count] identifiers of a session taken over from a lost half is released: QoS 2 publishes may go out. */
    fun identifiersReleased(count: Int) = Unit

    /** [tries] links in a row ended before the server answered the release: the QoS 2 publishes that waited are ended, the session is kept. */
    fun releaseNotAnswered(tries: Int) = Unit

    /** A CONNACK accepted the link; [resumed] when the server kept the session (Session Present). */
    fun connected(resumed: Boolean)

    /** The link ended: places not yet retired are dropped (their messages are redelivered on a resumed session). */
    fun linkEnded()

    /** [op], a message an earlier process left in the store, ended as [outcome]. Its bytes are given back already. */
    fun restoredEnded(
        op: RestoredPublish,
        outcome: MqttOutcome,
    ) = Unit

    /** A message an earlier process left in the store is over, and its place is free. */
    fun restoredIsOver() = Unit

    /** As [restoredIsOver], of one that was given up before a link ran it: its place is free when this pass has ended. */
    fun restoredIsGivenUp() = Unit

    /** The received message in [packet], which came at [at], waits from now on: it counts for the subscriptions it is for. [packet] stays the caller's. */
    fun waits(
        packet: ByteSegments,
        at: StoredAt,
    ): Unread = Unread.NotCounted

    /** The store has noted that the subscription of entry [entry] is dropped, or that what was deleted last with it is. */
    fun dropStored(entry: Long) = Unit

    /** The store stopped before that. */
    fun dropLost(entry: Long) = Unit

    /** What this pass had for the store is in its commit. */
    fun committed() = Unit

    /** Who holds most of what waits, for what the observer is told of a store that fills up. */
    fun mostUnread(): MostUnread = MostUnread.Nobody

    /** The session closes, and the last handler that was at work is done. Any thread. */
    fun handlersQuiet() = Unit

    /** A pass of the lane is over, on a link or without one. */
    fun passEnded() = Unit
}

/** A received message as it is counted while nobody has handled it ([Inbound.waits]). Lane only. */
internal interface Unread {
    /** A handler has it now: its packet is not looked at any more. */
    fun handed()

    /** It is handled, deleted, or left to the server. */
    fun over()

    object NotCounted : Unread {
        override fun handed() = Unit

        override fun over() = Unit
    }
}

/** A received packet copied into memory of its own, to be stored. */
internal sealed interface PacketCopy {
    class Of(
        val packet: ByteSegments,
    ) : PacketCopy

    /** Its handler is done with it. */
    object Gone : PacketCopy

    companion object {
        fun of(
            kept: ByteSegments,
            memory: BufferFactory,
        ): Of {
            val copy = memory.allocate(kept.size)
            // By index: a handler may be reading the same bytes, by a cursor of its own.
            kept.forEachRun { run -> for (i in run.position() until run.limit()) copy.writeByte(run[i]) }
            copy.resetForRead()
            return Of(byteSegmentsOfChunk(copy))
        }
    }
}

/** Where a message that is handed over comes from. */
internal enum class From {
    /** The link, just now. */
    Link,

    /** It waited for a reader. */
    Waiting,
}

/** Whether a received message has a handler. */
internal enum class Reception {
    Taken,

    /** Taken by a handler that ends with this process, as whoever asked the question does: never stored, however slow it is. */
    TakenForNow,

    /** Its reader has not come, or has no room, or something before it waits. */
    Waits,
}
