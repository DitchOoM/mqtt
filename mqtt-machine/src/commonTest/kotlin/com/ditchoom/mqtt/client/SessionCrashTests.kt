@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.notes
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** One process: from moment [endsAt] on nothing it does reaches the disk, the broker or the application's memory. */
private class Lifetime(
    private val endsAt: Int,
) {
    private enum class Being { Alive, Dead }

    private var being = Being.Alive
    var moments = 0
        private set
    val isOver: Boolean get() = being == Being.Dead

    /** The next moment; false when the process did not live to see it. */
    fun moment(): Boolean {
        if (being == Being.Alive && ++moments >= endsAt) being = Being.Dead
        return being == Being.Alive
    }
}

/** What a dead process still asks for is taken and goes nowhere. */
private class DiskOf(
    private val life: Lifetime,
    private val engine: MqttStoreEngine,
) : MqttStoreEngine by engine {
    override fun append(
        session: SessionKey,
        entry: EntryNumber,
        kind: EntryKind,
        bytes: ByteSegments,
        at: StoredAt,
        done: Place,
    ): Append = if (life.moment()) engine.append(session, entry, kind, bytes, at, done) else Append.Taken

    override fun note(
        session: SessionKey,
        entry: EntryNumber,
        note: EntryNote,
        done: Place,
    ): Noted = if (life.moment()) engine.note(session, entry, note, done) else Noted.Taken

    override fun endOfPass() {
        if (life.moment()) engine.endOfPass()
    }
}

/**
 * A broker by the book: a session and its subscriptions live until a clean CONNECT, which throws away what was queued. It answers at
 * once and uses packet identifiers again as soon as it may.
 */
private class BookBroker<C : Any>(
    private val proto: Proto<C>,
    private val qos: QoS,
) {
    private class Flight(
        val text: String,
        val id: Int,
    ) {
        var isReleased = false
    }

    private var session = SessionPresent.Absent
    private var subscribed = false
    private val flights = ArrayList<Flight>()
    private val queue = ArrayDeque<String>()

    /** What was published while the broker held the subscription: the client must get all of it. */
    val owed = ArrayList<String>()
    val owesNothing get() = flights.isEmpty() && queue.isEmpty()

    fun publish(text: String) {
        if (!subscribed) return
        owed += text
        queue += text
    }

    fun connected(connect: String): Pair<SessionPresent, List<ReadBuffer>> {
        if (connect.substring(18, 20).toInt(16) and 0b10 != 0) {
            session = SessionPresent.Absent
            subscribed = false
            flights.clear()
            queue.clear()
        }
        val present = session
        session = SessionPresent.Present
        val again = flights.map { if (it.isReleased) proto.ack(PacketType.PubRel, it.id, 0) else again(it) }
        return present to again + more()
    }

    private fun delivery(id: Int) =
        if (qos ==
            QoS.ExactlyOnce
        ) {
            Delivery.exactlyOnce(PacketId.of(id))
        } else {
            Delivery.atLeastOnce(PacketId.of(id))
        }

    private fun packet(f: Flight) = proto.publish(delivery(f.id), "t", f.text)

    private fun again(f: Flight) = proto.publish(delivery(f.id).redelivered(), "t", f.text)

    fun more(): List<ReadBuffer> =
        buildList {
            while (flights.size < 2 && queue.isNotEmpty()) {
                val f = Flight(queue.removeFirst(), (1..2).first { id -> flights.none { it.id == id } })
                flights += f
                add(packet(f))
            }
        }

    fun take(hex: String): List<ReadBuffer> {
        val id = hex.drop(4).take(4).toInt(16)
        return when (hex[0]) {
            '4', '7' -> {
                flights.removeAll { it.id == id }
                more()
            }
            '5' -> {
                flights.firstOrNull { it.id == id }?.isReleased = true
                listOf(proto.ack(PacketType.PubRel, id, 0))
            }
            '8' -> {
                subscribed = true
                listOf(proto.subAck(id, qos))
            }
            else -> fail("the client wrote $hex")
        }
    }
}

/**
 * A client with a store against a broker by the book, its process ended at every moment (before each call of the store, each answer of
 * it, each packet the broker gets, each message the application handles), then started once more. Nothing that was published while the
 * broker held the subscription is lost.
 */
abstract class SessionCrashTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private class App {
        val handled = ArrayList<String>()
    }

    /** What the application does besides: how long its handler takes, and when it closes the client. */
    private class Doing(
        val handler: Handler = Handler.Quick,
        val closesAt: Int = Int.MAX_VALUE,
    )

    private enum class Handler {
        Quick,

        /** It returns some passes after it began. */
        Slow,
    }

    private suspend fun TestScope.process(
        disk: InMemoryRecords,
        life: Lifetime,
        broker: BookBroker<C>,
        app: App,
        qos: QoS,
        subscribesAt: Int,
        publishes: Map<Int, String>,
        doing: Doing = Doing(),
    ) {
        val s = StoredClient.open(proto, this, disk, around = { DiskOf(life, it) })
        s.rig.start()
        val inbox = ArrayDeque<ReadBuffer>()
        val atWork = ArrayDeque<CompletableDeferred<Unit>>()

        fun subscribe() {
            backgroundScope.launch {
                s.rig.mqtt.subscribe(TopicFilter.of("t"), qos) {
                    readEach {
                        if (doing.handler == Handler.Slow) CompletableDeferred<Unit>().also { done -> atWork += done }.await()
                        if (life.moment()) {
                            app.handled +=
                                it.payload
                                    .hex()
                                    .chunked(2)
                                    .joinToString("") { b -> b.toInt(16).toChar().toString() }
                        }
                    }
                }
            }
        }
        repeat(90) { pass ->
            if (pass == subscribesAt) subscribe()
            if (pass == doing.closesAt) s.rig.mqtt.close()
            if (pass % 3 == 0) atWork.removeFirstOrNull()?.complete(Unit)
            s.rig.step()
            if (s.rig.closed != null) {
                // The program goes on for a while: what its handlers still do is done, whether the client heard of it or not.
                while (atWork.isNotEmpty()) {
                    atWork.removeFirst().complete(Unit)
                    s.rig.step()
                }
                return
            }
            if (pass == CONNECTS_AT) {
                s.rig.step()
                s.rig.link = s.rig.transport.open()
                val connect = s.rig.link.writtenHex()
                if (!life.moment()) return
                val (present, packets) = broker.connected(connect)
                s.rig.feed(proto.connAck(present, 0xFFFF))
                inbox += packets
            }
            publishes[pass]?.let {
                broker.publish(it)
                inbox += broker.more()
            }
            if (pass > CONNECTS_AT && s.rig.link.isEnded) inbox.clear()
            while (inbox.isNotEmpty()) s.rig.feed(inbox.removeFirst())
            s.rig.step()
            s.settle { life.moment() }
            if (pass >= CONNECTS_AT) {
                for (packet in s.rig.packets()) {
                    if (!life.moment()) return
                    // DISCONNECT: the broker ends the link, and keeps the session.
                    if (packet[0] == 'e') s.rig.link.finish() else inbox += broker.take(packet)
                }
            }
            if (life.isOver) return
            if (pass > 20 && inbox.isEmpty() && broker.owesNothing && s.engine.packets().isEmpty()) return
        }
        fail("did not end: stored ${s.engine.packets()}, notes ${s.engine.notes()}, handled ${app.handled}, owed ${broker.owed}")
    }

    private fun runs(
        qos: QoS,
        secondSubscribesAt: Int,
    ) = runTest {
        var at = Int.MAX_VALUE
        var moments = 0
        var endsAt = 0
        while (endsAt <= moments) {
            val disk = InMemoryRecords()
            val broker = BookBroker(proto, qos)
            val app = App()
            val life = Lifetime(at)
            process(disk, life, broker, app, qos, 0, FIRST)
            if (at == Int.MAX_VALUE) {
                moments = life.moments
            } else {
                broker.publish("d")
                process(disk, Lifetime(Int.MAX_VALUE), broker, app, qos, secondSubscribesAt, mapOf(9 to "e"))
            }
            val lost = broker.owed - app.handled.toSet()
            assertEquals(emptyList(), lost, "ended at moment $at of $moments: owed ${broker.owed}, handled ${app.handled}")
            at = ++endsAt
        }
    }

    /** The first process closes its client at pass [closesAt], with a slow handler; the second goes on. */
    private suspend fun TestScope.closed(
        qos: QoS,
        closesAt: Int,
        life: Lifetime,
    ): Pair<BookBroker<C>, App> {
        val disk = InMemoryRecords()
        val broker = BookBroker(proto, qos)
        val app = App()
        process(disk, life, broker, app, qos, 0, FIRST, Doing(Handler.Slow, closesAt))
        broker.publish("d")
        process(disk, Lifetime(Int.MAX_VALUE), broker, app, qos, 0, mapOf(9 to "e"))
        return broker to app
    }

    /** Whenever the client is closed: a message whose handler began is not handled again, and none is lost. */
    @Test
    fun aCloseAtAnyPassRepeatsAndLosesNothingAtQos2() =
        runTest {
            for (closesAt in 0..CLOSES_UNTIL) {
                val (broker, app) = closed(QoS.ExactlyOnce, closesAt, Lifetime(Int.MAX_VALUE))
                assertEquals(broker.owed, app.handled, "closed at pass $closesAt")
            }
        }

    @Test
    fun aCloseAtAnyPassLosesNothingAtQos1() =
        runTest {
            for (closesAt in 0..CLOSES_UNTIL) {
                val (broker, app) = closed(QoS.AtLeastOnce, closesAt, Lifetime(Int.MAX_VALUE))
                assertEquals(emptyList(), broker.owed - app.handled.toSet(), "closed at pass $closesAt")
            }
        }

    /** The process ends at every moment of a close that waits for its handler: only what was handled and not noted yet may come again. */
    @Test
    fun aProcessThatEndsWhileItClosesLosesNothingAndRepeatsAtMostTheOneItHandledLast() =
        runTest {
            var moments = 0
            var endsAt = 0
            var at = Int.MAX_VALUE
            val repeated = HashSet<Int>()
            while (endsAt <= moments) {
                val life = Lifetime(at)
                val (broker, app) = closed(QoS.ExactlyOnce, CLOSES_BUSY, life)
                if (at == Int.MAX_VALUE) moments = life.moments
                assertEquals(broker.owed.toSet(), app.handled.toSet(), "ended at moment $at of $moments")
                val twice = app.handled.size - app.handled.toSet().size
                // What the first run handled last is what the second begins with, or it is not repeated at all.
                assertEquals(app.handled.zipWithNext().count { (a, b) -> a == b }, twice, "ended at moment $at of $moments: ${app.handled}")
                if (at == Int.MAX_VALUE) assertEquals(0, twice, "a close that went to its end repeats nothing: ${app.handled}")
                repeated += twice
                at = ++endsAt
            }
            assertEquals(setOf(0, 1), repeated, "the end came before and after the note that the last one is handled")
        }

    /**
     * A subscription with three unread messages is dropped, and the process ends at every moment of that; the store commits each record by
     * itself. The next run either has it as it was, with all of them, or finishes the drop: nothing of it is left, and the server is told.
     */
    @Test
    fun aDropIsWholeOrNotBegunWheneverTheProcessEnds() =
        runTest {
            for (qos in listOf(QoS.AtLeastOnce, QoS.ExactlyOnce)) {
                var moments = 0
                var endsAt = 0
                var at = Int.MAX_VALUE
                val ends = HashSet<Boolean>()
                while (endsAt <= moments) {
                    val life = Lifetime(at)
                    ends += dropped(qos, life, "$qos, ended at moment $at of $moments")
                    if (at == Int.MAX_VALUE) moments = life.moments
                    at = ++endsAt
                }
                assertEquals(setOf(true, false), ends, "both were seen")
            }
        }

    private fun delivery(
        qos: QoS,
        id: Int,
    ) = if (qos == QoS.ExactlyOnce) Delivery.exactlyOnce(PacketId.of(id)) else Delivery.atLeastOnce(PacketId.of(id))

    private suspend fun TestScope.dropped(
        qos: QoS,
        life: Lifetime,
        at: String,
    ): Boolean {
        val disk = InMemoryRecords()
        val first = StoredClient.open(proto, this, disk)
        first.rig.live()
        for (filter in listOf("old", "t")) {
            backgroundScope.launch { first.rig.mqtt.subscribe(TopicFilter.of(filter), qos) { readEach { } } }
            first.answers()
            for (p in first.rig.packets()) first.rig.feed(proto.subAck(first.rig.listId(p), qos))
            first.answers()
        }
        first.rig.mqtt.close()
        first.answers()
        first.rig.link.finish()
        first.answers()

        var toldTheServer = false

        suspend fun run(life: Lifetime): StoredClient<C> {
            val s = StoredClient.open(proto, this, disk, around = { DiskOf(life, it) }, maxPerPass = 1)
            s.rig.live(SessionPresent.Present)
            s.answers()
            return s
        }

        fun StoredClient<C>.goesOn(life: Lifetime) {
            repeat(12) {
                rig.step()
                settle { life.moment() }
                for (packet in rig.packets()) {
                    if (!life.moment()) return
                    if (!packet.startsWith("a2")) continue
                    toldTheServer = true
                    rig.feed(proto.unsubAck(rig.listId(packet)))
                }
            }
        }
        val before = run(Lifetime(Int.MAX_VALUE))
        for (i in 1..3) before.rig.publishIn(delivery(qos, i), "old", "$i").also { before.answers() }
        before.rig.publishIn(delivery(qos, 4), "t", "4").also { before.answers() }

        val mortal = run(life)
        mortal.goesOn(life)
        var answer: DropResult? = null
        backgroundScope.launch {
            val result =
                mortal.rig.mqtt.kept
                    .drop(TopicFilter.of("old"))
            if (!life.isOver) answer = result
        }
        mortal.goesOn(life)

        val next = run(Lifetime(Int.MAX_VALUE))
        next.goesOn(Lifetime(Int.MAX_VALUE))
        val old =
            next.rig.mqtt.kept
                .subscriptions()
                .singleOrNull { it.filter.toString() == "old" }
        if (old != null) {
            assertEquals(3, (old.unread as UnreadMessages.Of).messages, at)
            assertEquals(false, toldTheServer, at)
            assertEquals(null, answer, "$at: it was not said to be dropped")
        } else {
            assertEquals(listOf("4"), next.texts(), at)
            assertEquals(true, toldTheServer, at)
            assertEquals(
                1,
                next.rig.mqtt.kept
                    .subscriptions()
                    .size,
                at,
            )
        }
        return old == null
    }

    @Test
    fun nothingIsLostAtQos1() = runs(QoS.AtLeastOnce, secondSubscribesAt = 0)

    @Test
    fun nothingIsLostAtQos2() = runs(QoS.ExactlyOnce, secondSubscribesAt = 0)

    /** The second process is connected, and has what the broker queued, before its application subscribes. */
    @Test
    fun nothingIsLostAtQos1WhenTheApplicationIsNotReadyYet() = runs(QoS.AtLeastOnce, secondSubscribesAt = 12)

    @Test
    fun nothingIsLostAtQos2WhenTheApplicationIsNotReadyYet() = runs(QoS.ExactlyOnce, secondSubscribesAt = 12)

    private companion object {
        const val CONNECTS_AT = 2
        val FIRST = mapOf(8 to "a", 9 to "b", 12 to "c")

        /** Every message of [FIRST] is handled by then, slow as the handler is. */
        const val CLOSES_UNTIL = 30

        /** One message is with the handler, and another waits for it. */
        const val CLOSES_BUSY = 13
    }
}

class SessionCrash311Test : SessionCrashTests<Unit>(V311)

class SessionCrash5Test : SessionCrashTests<DisconnectReason>(V5)
