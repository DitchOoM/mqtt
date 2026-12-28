@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** The program ends here, as the test planned. */
private class Dead : Error()

/** Counts the moments of one run, and ends it at one of them. */
private class Life(
    private val endsAt: Int,
    val isSecond: Boolean = false,
) {
    var moments = 0
        private set

    fun moment() {
        if (++moments >= endsAt) throw Dead()
    }
}

/** The broker: what a crash of the client does not touch. It answers at once, packet for packet, and uses an identifier again as soon as it may. */
private class ScriptedBroker<C : Any>(
    private val proto: Proto<C>,
    private val qos: QoS,
) {
    val delivered = ArrayList<String>()
    private val heldIds = HashSet<Int>()

    private class Flight(
        val text: String,
    ) {
        var isReleased = false
    }

    private val flights = LinkedHashMap<Int, Flight>()
    private val waiting = ArrayDeque(RECEIVED)
    val owesNothing: Boolean get() = flights.isEmpty() && waiting.isEmpty()

    private fun packet(
        id: Int,
        text: String,
    ) = proto.publish(
        if (qos ==
            QoS.ExactlyOnce
        ) {
            Delivery.exactlyOnce(PacketId.of(id))
        } else {
            Delivery.atLeastOnce(PacketId.of(id))
        },
        "t/a",
        text,
    )

    private fun again(
        id: Int,
        text: String,
    ) = proto.publish(
        (if (qos == QoS.ExactlyOnce) Delivery.exactlyOnce(PacketId.of(id)) else Delivery.atLeastOnce(PacketId.of(id))).redelivered(),
        "t/a",
        text,
    )

    /**
     * What it sends first on a link. A client that asks for a fresh session has nothing stored, so it owes nothing: the broker forgets
     * the identifiers, and this one sends what was never acknowledged as new messages. (One that drops them is why a client must
     * remember that it has a session, also when nothing is owed.)
     */
    fun connected(present: SessionPresent): List<com.ditchoom.buffer.ReadBuffer> {
        if (present == SessionPresent.Present) {
            return flights.map { (id, f) -> if (f.isReleased) proto.ack(PacketType.PubRel, id, 0) else again(id, f.text) } + more()
        }
        heldIds.clear()
        for (f in flights.values.toList().asReversed()) if (!f.isReleased) waiting.addFirst(f.text)
        flights.clear()
        return more()
    }

    private fun more() =
        buildList {
            while (flights.size < 2 && waiting.isNotEmpty()) {
                val id = (1..2).first { it !in flights }
                val text = waiting.removeFirst()
                flights[id] = Flight(text)
                add(packet(id, text))
            }
        }

    /** Takes one packet of the client, as hex, and answers. */
    fun take(hex: String): List<com.ditchoom.buffer.ReadBuffer> {
        val body = hex.drop(4)
        return when (hex[0]) {
            '3' -> {
                val id = body.drop(10).take(4).toInt(16)
                val text = text(hex)
                when (hex[1].digitToInt(16) shr 1 and 3) {
                    1 -> {
                        delivered += text
                        listOf(proto.ack(PacketType.PubAck, id, 0))
                    }
                    else -> {
                        if (heldIds.add(id)) delivered += text
                        listOf(proto.ack(PacketType.PubRec, id, 0))
                    }
                }
            }
            '4' -> over(id(body))
            '5' -> {
                flights[id(body)]?.isReleased = true
                listOf(proto.ack(PacketType.PubRel, id(body), 0))
            }
            '6' -> {
                heldIds -= id(body)
                listOf(proto.ack(PacketType.PubComp, id(body), 0))
            }
            '7' -> over(id(body))
            else -> fail("the client wrote $hex")
        }
    }

    private fun over(id: Int): List<com.ditchoom.buffer.ReadBuffer> {
        flights -= id
        return more()
    }

    private fun id(body: String) = body.take(4).toInt(16)

    companion object {
        val SENT = listOf("oA", "oB", "oC")
        val RECEIVED = listOf("iA", "iB", "iC")

        fun text(hex: String) = hex.takeLast(4).chunked(2).joinToString("") { it.toInt(16).toChar().toString() }
    }
}

/**
 * The real machine over the in-memory store, with a broker that answers at once: three messages each way, the program ending at each
 * moment of its run (before every call to the store, every answer of it, every packet the broker gets), and a second program that
 * finishes what is owed.
 */
abstract class MachineCrashTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** What the application did, whatever happens to the client. */
    private class App {
        val handed = ArrayList<String>()

        /** Handed over, and "handled" was not reported stored. */
        val unsure = HashSet<String>()
        val acknowledged = HashSet<String>()
    }

    private class Mortal(
        private val engine: MqttStoreEngine,
        private val life: Life,
    ) : MqttStoreEngine by engine {
        override fun append(
            session: SessionKey,
            entry: EntryNumber,
            kind: EntryKind,
            bytes: ByteSegments,
            at: StoredAt,
            done: Place,
        ): Append {
            life.moment()
            return engine.append(session, entry, kind, bytes, at, done)
        }

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted {
            life.moment()
            return engine.note(session, entry, note, done)
        }

        override fun endOfPass() {
            life.moment()
            engine.endOfPass()
        }
    }

    /** What the broker still knows of the session when a process connects. */
    private enum class Knows { Nothing, TheSession }

    private suspend fun run(
        disk: InMemoryRecords,
        life: Life,
        broker: ScriptedBroker<C>,
        app: App,
        qos: QoS,
        knows: Knows = Knows.TheSession,
    ) {
        lateinit var records: Records.In
        val store = InMemoryStore(BufferFactory.managed(), StoreBounds.Unbounded, Int.MAX_VALUE, disk)
        val opening =
            store.open { place, how ->
                life.moment()
                check(how == Settlement.Done)
                records.settle(place, how)
            }
        val engine = assertIs<StoreOpening.Opened>(opening).engine
        val stored = engine.packets().map { ScriptedBroker.text(it) }
        records = Records.In(Mortal(engine, life), STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("rig"), engine.session())
        val rig = Rig(proto, records = records, start = SessionStart.Resume)
        val present =
            if (rig.machines.atServer.connectStart == SessionStart.Resume &&
                life.isSecond && knows == Knows.TheSession
            ) {
                SessionPresent.Present
            } else {
                SessionPresent.Absent
            }
        rig.live(present)
        val ops = HashMap<String, RecPublish>()

        fun publish(text: String) {
            val op = RecPublish(rig.machines, proto.publishBody("t/a", text, qos), qos)
            rig.session.reserve(op, { fail("full") }, { fail("ended: $it") }) { seq ->
                op.placed(rig.session, seq)
                rig.session.submit(seq)
            }
            ops[text] = op
        }
        // What the application knows to be neither sent nor stored, it publishes (again).
        for (text in ScriptedBroker.SENT) if (text !in app.acknowledged && text !in stored) publish(text)
        val inbox = ArrayDeque(broker.connected(present))
        var handledUpTo = 0
        val handledIn = HashMap<Int, String>()
        repeat(200) { pass ->
            while (inbox.isNotEmpty()) rig.link.feed(inbox.removeFirst())
            rig.link.flush()
            for ((text, op) in ops) {
                if (op.rec.milestones.any { it.kind == MqttOutcome.RECEIVED } ||
                    op.rec.settled != null
                ) {
                    app.acknowledged += text
                }
            }
            val _ = rig.machines.store.endOfPass(rig.clock.now())
            // "Handled" is stored once the pass it was noted in has been committed.
            handledIn.remove(pass - 2)?.let { app.unsure -= it }
            for (packet in packets(rig.written())) {
                life.moment()
                inbox += broker.take(packet)
            }
            // The application is slow: one message in every other pass.
            val ordered = rig.inbound.ordered
            if (pass % 2 == 0 && handledUpTo < ordered.size) {
                val (seq, hex) = ordered[handledUpTo++]
                val text = ScriptedBroker.text(hex)
                app.handed += text
                app.unsure += text
                life.moment()
                rig.machines.places.settle(seq, Settlement.Done)
                handledIn[pass] = text
            }
            if (pass > 20 && inbox.isEmpty() && broker.owesNothing && engine.packets().isEmpty()) return
        }
        fail(
            "the exchanges did not end: stored ${engine.packets()}, notes ${engine.notes()}, delivered ${broker.delivered}, handed ${app.handed}",
        )
    }

    private fun packets(hex: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < hex.length) {
            val end = i + 4 + hex.substring(i + 2, i + 4).toInt(16) * 2
            out += hex.substring(i, end)
            i = end
        }
        return out
    }

    private suspend fun survives(
        qos: QoS,
        endsAt: Int,
        at: String,
    ): Int {
        val disk = InMemoryRecords()
        val broker = ScriptedBroker(proto, qos)
        val app = App()
        val life = Life(endsAt)
        var unsure = emptySet<String>()
        try {
            run(disk, life, broker, app, qos)
        } catch (_: Dead) {
            unsure = app.unsure.toSet()
            app.unsure.clear()
            run(disk, Life(Int.MAX_VALUE, isSecond = true), broker, app, qos)
        }
        if (qos == QoS.ExactlyOnce) {
            assertEquals(ScriptedBroker.SENT, broker.delivered.sorted(), "$at: what the broker delivered of ours")
        } else {
            assertEquals(ScriptedBroker.SENT, broker.delivered.distinct().sorted(), "$at: at least once")
        }
        assertEquals(ScriptedBroker.RECEIVED, app.handed.distinct().sorted(), "$at: what the application got")
        if (qos == QoS.ExactlyOnce) {
            val twice = app.handed.filter { t -> app.handed.count { it == t } > 1 }.toSet()
            assertEquals(emptySet(), twice - unsure, "$at: handed over twice, though \"handled\" was stored; all: ${app.handed}")
        }
        return life.moments
    }

    private suspend fun everyMoment(qos: QoS) {
        val moments = survives(qos, Int.MAX_VALUE, "no crash")
        for (at in 1..moments) survives(qos, at, "ended at moment $at of $moments")
    }

    /**
     * The first process ends at one moment, the broker loses the session, the second process ends at one moment too, and a third finishes:
     * a message may arrive twice, and none is lost. Of the first process every third moment, of the second each one.
     */
    @Test
    fun nothingIsLostWhenTheBrokerForgetsTheSessionAndTheNextProcessEndsToo() =
        runTest {
            var first = 1
            while (true) {
                var second = 1
                var moments: Int
                do {
                    val disk = InMemoryRecords()
                    val broker = ScriptedBroker(proto, QoS.ExactlyOnce)
                    val app = App()
                    val one = Life(first)
                    try {
                        run(disk, one, broker, app, QoS.ExactlyOnce)
                        return@runTest
                    } catch (_: Dead) {
                    }
                    val two = Life(second, isSecond = true)
                    try {
                        run(disk, two, broker, app, QoS.ExactlyOnce, Knows.Nothing)
                    } catch (_: Dead) {
                        run(disk, Life(Int.MAX_VALUE, isSecond = true), broker, app, QoS.ExactlyOnce)
                    }
                    moments = two.moments
                    val at = "ended at moment $first, forgotten, ended at moment $second"
                    assertEquals(ScriptedBroker.SENT, broker.delivered.distinct().sorted(), "$at: what the broker delivered of ours")
                    assertEquals(ScriptedBroker.RECEIVED, app.handed.distinct().sorted(), "$at: what the application got")
                    second++
                } while (second <= moments)
                first += 3
            }
        }

    @Test
    fun qos2SurvivesACrashAtEveryMoment() = runTest { everyMoment(QoS.ExactlyOnce) }

    @Test
    fun qos1SurvivesACrashAtEveryMoment() = runTest { everyMoment(QoS.AtLeastOnce) }
}

class MachineCrash311Test : MachineCrashTests<Unit>(V311)

class MachineCrash5Test : MachineCrashTests<DisconnectReason>(V5)
