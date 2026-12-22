@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeping a message costs the client nothing: a QoS 1 publish that waits for its record, is written, acknowledged and noted as over
 * allocates exactly what the same publish without a store does, and copies nothing (the store is given the message's own memory). The
 * store here allocates nothing itself, so the difference is the client's. `jvmTest` measures under C2, `jvmTestC1` under C1 only.
 */
class StoreAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Reads what it is given, and answers at the end of the pass. */
    private class Sink : MqttStoreEngine {
        lateinit var records: Records.In
        private val places = LongArray(1024)
        private var count = 0
        var read = 0L
        override val state: StoreState get() = StoreState.Working

        override fun append(
            session: SessionKey,
            entry: EntryNumber,
            kind: EntryKind,
            bytes: ByteSegments,
            at: StoredAt,
            done: Place,
        ): Append {
            bytes.forEachRun { read += it.remaining() }
            bytes.close()
            places[count++] = done.raw
            return Append.Taken
        }

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted {
            places[count++] = done.raw
            return Noted.Taken
        }

        override fun forget(
            session: SessionKey,
            done: Place,
        ): Noted = note(session, EntryNumber(0), EntryNote.Over, done)

        override fun endOfPass() {
            val n = count
            count = 0
            for (i in 0 until n) records.settle(Place(places[i]), Settlement.Done)
        }

        override suspend fun recover(
            session: SessionKey,
            each: (StoredRecord) -> Unit,
        ): Recovered = Recovered.NothingStored

        override suspend fun <R> read(
            session: SessionKey,
            entry: EntryNumber,
            block: (ReadBuffer) -> R,
        ): StoreRead<R> = StoreRead.Gone

        override suspend fun close() = Unit
    }

    private fun start(block: suspend () -> Unit) = block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

    private fun <C : Any> perRound(
        proto: Proto<C>,
        records: Records,
        name: String,
    ): Long {
        val transport = VirtualTransport(VirtualClock())
        val drains = DrainStart { it.drain() }
        val mqtt =
            if (proto === V311) {
                Mqtt(transport, Mqtt311Connect("gate").withKeepAlive(KeepAlive.seconds(0)), MqttSettings.Default, drains, records)
            } else {
                Mqtt5(transport, Mqtt5Connect("gate").withKeepAlive(KeepAlive.seconds(0)), MqttSettings.Default, drains, records = records)
            }
        start { mqtt.run() }
        val link: MachineHarness = transport.open()
        link.discardOutput()
        link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        val topic = TopicName.of("sensors/a/b")
        val payload: PlatformBuffer = BufferFactory.Default.allocate(64.bytes)
        payload.writeBytes(ByteArray(64), 0, 64)
        payload.resetForRead()
        // A place's slot follows the one before: the identifiers go round.
        val acks = Array(mqtt.core.session.slots) { proto.ack(PacketType.PubAck, it + 1, 0) }
        var next = 0
        var least = Long.MAX_VALUE
        start {
            repeat(ROUNDS * 4) { round ->
                val before = threads.getCurrentThreadAllocatedBytes()
                for (i in 0 until OPS) {
                    mqtt.core.publish(topic, payload, QoS.AtLeastOnce, Retain.NotRetained, Until.Placed)
                    link.discardOutput()
                    val ack = acks[next]
                    next = (next + 1) % acks.size
                    ack.position(0)
                    link.feed(ack)
                }
                val spent = threads.getCurrentThreadAllocatedBytes() - before
                if (round >= ROUNDS * 3) least = minOf(least, spent)
            }
        }
        assertEquals(0, mqtt.core.unsettled(), "$name: every publish was acknowledged")
        println("ALLOC ${proto.name} QoS 1 publish to PUBACK, $name: least of $ROUNDS rounds of $OPS = $least B")
        return least
    }

    private fun <C : Any> gate(proto: Proto<C>) {
        val without = perRound(proto, Records.None, "no store")
        val sink = Sink()
        sink.records = Records.In(sink, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("gate"), StoredSession.Empty)
        val with = perRound(proto, sink.records, "with a store")
        assertTrue(sink.read > ROUNDS * OPS * 64L, "the store read ${sink.read} bytes")
        assertEquals(without, with, "${proto.name}: keeping $OPS messages allocated ${with - without} B")
    }

    @Test
    fun mqtt311() = gate(V311)

    @Test
    fun mqtt5() = gate(V5)

    private companion object {
        const val OPS = 5_000
        const val ROUNDS = 8
    }
}
