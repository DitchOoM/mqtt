@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import kotlin.jvm.JvmInline

/** The ring's own number for one record's place in the receive order; the engine settles it, from any thread, once. */
@MqttEngineApi
@JvmInline
value class Place(
    val raw: Long,
)

/**
 * What the engine settles places with: the session's ring. A settle for a place that was already settled, or is not the
 * ring's any more, answers a [Settle] that says so; the engine settles a place exactly once and ignores the answer.
 */
@MqttEngineApi
fun interface PlaceSettler {
    fun settle(
        place: Place,
        how: Settlement,
    ): Settle
}

/** Opens an engine bound to the [PlaceSettler] of the session that uses it. What the contract suite takes. */
@MqttEngineApi
fun interface MqttStoreEngineFactory {
    fun open(settler: PlaceSettler): MqttStoreEngine
}

/** What one stored record is. Replay applies them in append order. */
@MqttEngineApi
sealed interface RecordKind {
    /** A QoS 1/2 PUBLISH received from the peer. */
    data object InboundPublish : RecordKind

    /** The QoS 2 receiver released the packet id (PUBREL seen, PUBCOMP due). */
    data object Released : RecordKind

    /** The application handler finished with an inbound message. */
    data object Handled : RecordKind

    /** A PUBLISH we sent and have not seen acknowledged. */
    data object OutboundPublish : RecordKind

    /** The peer acknowledged an outbound PUBLISH. */
    data object Acked : RecordKind

    /** A subscription the session holds. */
    data object Subscription : RecordKind

    /** A subscription the session dropped. */
    data object Unsubscribed : RecordKind
}

/** Whether an engine took an append. */
@MqttEngineApi
sealed interface Append {
    /** The engine owns the bytes now and settles the place at the end of a pass. */
    data object Taken : Append

    /** Backpressure: stop reading the link. Nothing was taken (the caller still owns the bytes and the place is not settled); never a drop. */
    data object Full : Append
}

/** One record replayed by [MqttStoreEngine.recover]: valid inside the callback only; copy to keep. */
@MqttEngineApi
class RecoveredRecord(
    val kind: RecordKind,
    val bytes: ReadBuffer,
)

/** How a recovery ended. */
@MqttEngineApi
sealed interface Recovered {
    /** The engine holds nothing for the session. */
    data object NothingStored : Recovered

    /** Every stored record of the session was replayed, [count] of them, in append order. */
    class Replayed(
        val count: Int,
    ) : Recovered
}

/**
 * Where an MQTT session's records live, written on the connection's loop: [append] never suspends and never blocks,
 * the group commit is [endOfPass]. An engine is built for one [PlaceSettler] ([MqttStoreEngineFactory]).
 *
 * Contract, checked by `StoreEngineContract` in mqtt-testkit:
 * - every append answered [Append.Taken] has its place settled [Settlement.Done] exactly once, by the end of the pass that
 *   follows it, in append order; the bytes are closed by then;
 * - nothing a pass did not append is settled;
 * - [recover] replays a session's settled records in append order, and nothing of another session.
 */
@MqttEngineApi
interface MqttStoreEngine {
    /** Takes [bytes] over (closes them when done) for [session]; [done] is settled when the record is as durable as the engine promises. */
    fun append(
        session: SessionKey,
        record: RecordKind,
        bytes: ByteSegments,
        done: Place,
    ): Append

    /** Called once per loop pass, after the last append of the pass: the group commit. */
    fun endOfPass()

    /** Replays what the session stored, off the loop. */
    suspend fun recover(
        session: SessionKey,
        each: RecoveredRecord.() -> Unit,
    ): Recovered
}
