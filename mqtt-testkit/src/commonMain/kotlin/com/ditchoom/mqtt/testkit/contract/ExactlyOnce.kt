@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.sansio.Settlement
import kotlin.test.assertEquals
import kotlin.test.fail

/** The four packets of a QoS 2 exchange, in either direction. */
private sealed interface Packet {
    val id: Int

    data class Publish(
        override val id: Int,
        val text: String,
    ) : Packet

    data class PubRec(
        override val id: Int,
    ) : Packet

    data class PubRel(
        override val id: Int,
    ) : Packet

    data class PubComp(
        override val id: Int,
    ) : Packet
}

private const val WINDOW = 2

/** What a crash of the client does not touch: the broker, and what the application did and was told. */
private class World {
    /** What the application publishes, and what it receives once handed over. */
    val toPublish = listOf("out A", "out B", "out C")
    val toReceive = listOf("in A", "in B", "in C")

    /** Published, and the application was told that the client has it. */
    val accepted = HashSet<String>()
    val handed = ArrayList<String>()

    /** Handed over, and the client did not yet know for sure that the application is done with it. */
    val handledUnsaid = HashSet<String>()

    val delivered = ArrayList<String>()
    private val heldIds = HashSet<Int>()

    private class Flight(
        val text: String,
    ) {
        var released = false
    }

    private val flights = LinkedHashMap<Int, Flight>()
    private val waiting = ArrayDeque(toReceive)

    /** What the broker sends first on a link: what it still owes, then what is new. */
    fun connected(): List<Packet> {
        val again = flights.map { (id, f) -> if (f.released) Packet.PubRel(id) else Packet.Publish(id, f.text) }
        return again + more()
    }

    private fun more(): List<Packet> {
        val new = ArrayList<Packet>()
        while (flights.size < WINDOW && waiting.isNotEmpty()) {
            val id = (1..WINDOW).first { it !in flights }
            val text = waiting.removeFirst()
            flights[id] = Flight(text)
            new += Packet.Publish(id, text)
        }
        return new
    }

    /** The broker answers at once, as fast as a peer can. */
    fun receive(packet: Packet): List<Packet> =
        when (packet) {
            is Packet.Publish -> {
                if (heldIds.add(packet.id)) delivered += packet.text
                listOf(Packet.PubRec(packet.id))
            }
            is Packet.PubRel -> {
                heldIds -= packet.id
                listOf(Packet.PubComp(packet.id))
            }
            is Packet.PubRec -> {
                flights[packet.id]?.released = true
                listOf(Packet.PubRel(packet.id))
            }
            is Packet.PubComp -> {
                flights -= packet.id
                more()
            }
        }
}

/**
 * A QoS 2 session as the contract means it: it sends and hands over only what is stored, and rebuilds itself from the store. The
 * application is slow: the broker lets go of a packet identifier, and uses it again, before the message under it is handled.
 */
private class Exchanges(
    private val run: StoreRun,
    private val fate: StoreFate,
    private val key: SessionKey,
    private val world: World,
) {
    private class Out(
        val entry: Long,
        val text: String,
    )

    private class In(
        val id: Int,
        val entry: Long,
        val text: String,
    ) {
        var isStored = false
        var isReleased = false
        var isHandled = false
        var isHandledStored = false

        /** Whether PUBREC waits for the application, or only for the store: both are allowed, and every "A" waits. */
        val isAckedWhenHandled = text.endsWith("A")
        val mayBeAcked: Boolean get() = isStored && (isHandledStored || !isAckedWhenHandled)
    }

    private val outbound = LinkedHashMap<Int, Out>()
    private val inbound = LinkedHashMap<Int, In>()
    private var nextEntry = 1L
    private val inbox = ArrayDeque<Packet>()
    private val whenStored = HashMap<Long, () -> Unit>()
    private val ready = ArrayDeque<() -> Unit>()
    private val handler = ArrayDeque<In>()
    private val toPublish = ArrayDeque<String>()

    init {
        run.onSettled = { place, how ->
            if (how != Settlement.Done) fail("place $place was settled $how, and the storage works")
            whenStored.remove(place)?.let { ready += it }
        }
    }

    suspend fun resume() {
        val known = ArrayList<String>()
        val entries = LinkedHashMap<Long, Write.Opens>()
        val notes = HashMap<Long, HashSet<EntryNote>>()
        for (w in run.engine.replayed(key)) {
            when (w) {
                is Write.Opens -> entries[w.entry] = w
                is Write.Notes -> notes.getOrPut(w.entry) { HashSet() } += w.note
                is Write.Forgets -> fail("a store replays what is there, not what was forgotten")
            }
        }
        for ((entry, w) in entries) {
            nextEntry = maxOf(nextEntry, entry + 1)
            val id = w.text.substringBefore('|').toInt()
            val text = w.text.substringAfter('|')
            val noted = notes[entry].orEmpty()
            if (w.kind is EntryKind.OutboundPublish) {
                known += text
                outbound[id] = Out(entry, text)
                val again = if (EntryNote.PeerHasIt in noted) Packet.PubRel(id) else Packet.Publish(id, text)
                ready += { send(again) }
            } else {
                val message = In(id, entry, text)
                message.isStored = true
                message.isReleased = EntryNote.Released in noted
                message.isHandled = EntryNote.Handled in noted
                message.isHandledStored = message.isHandled
                if (!message.isReleased) inbound[id] = message
                if (message.isHandled) finish(message) else handler += message
            }
        }
        toPublish += world.toPublish.filter { it !in world.accepted && it !in known }
        inbox += world.connected()
    }

    suspend fun untilNothingIsOwed() {
        repeat(MAX_PASSES) {
            // One pass takes everything it can: the peer's answers are noted while earlier places are still open.
            do {
                while (ready.isNotEmpty()) ready.removeFirst()()
                while (inbox.isNotEmpty()) take(inbox.removeFirst())
                while (toPublish.isNotEmpty() && outbound.size < WINDOW) publish(toPublish.removeFirst())
            } while (ready.isNotEmpty() || inbox.isNotEmpty())
            if (whenStored.isEmpty() && handler.isNotEmpty()) hand(handler.removeFirst())
            run.commit()
            if (ready.isEmpty() && inbox.isEmpty() && handler.isEmpty() && toPublish.isEmpty() && whenStored.isEmpty()) return
        }
        fail("the exchanges did not end; waiting for places ${whenStored.keys}, settled ${run.settled}")
    }

    private fun write(
        write: Write,
        stored: () -> Unit,
    ) {
        // The engine may settle inside the call: what waits for the place is there before.
        val next = run.taken.size.toLong()
        whenStored[next] = stored
        val place = run.write(write)
        if (place != next) fail("$write got place $place, not $next")
    }

    private fun note(
        entry: Long,
        note: EntryNote,
        stored: () -> Unit = { },
    ) = write(Write.Notes(key, entry, note), stored)

    private fun send(packet: Packet) {
        fate.moment()
        inbox += world.receive(packet)
    }

    private fun publish(text: String) {
        val id = (1..WINDOW).first { it !in outbound }
        val entry = nextEntry++
        outbound[id] = Out(entry, text)
        write(Write.Opens(key, entry, EntryKind.OutboundPublish.of(PublishKey.None, Leaves.AtOnce), "$id|$text")) {
            world.accepted += text
            send(Packet.Publish(id, text))
        }
    }

    private fun take(packet: Packet) {
        when (packet) {
            is Packet.PubRec -> outbound[packet.id]?.let { note(it.entry, EntryNote.PeerHasIt) { send(Packet.PubRel(packet.id)) } }
            is Packet.PubComp -> outbound.remove(packet.id)?.let { note(it.entry, EntryNote.Over) }
            is Packet.Publish -> received(packet)
            is Packet.PubRel -> {
                val message = inbound.remove(packet.id)
                if (message == null) {
                    send(Packet.PubComp(packet.id))
                } else {
                    note(message.entry, EntryNote.Released) { send(Packet.PubComp(packet.id)) }
                    message.isReleased = true
                    finish(message)
                }
            }
        }
    }

    private fun received(packet: Packet.Publish) {
        val again = inbound[packet.id]
        if (again != null) {
            if (again.mayBeAcked) send(Packet.PubRec(packet.id))
            return
        }
        val message = In(packet.id, nextEntry++, packet.text)
        inbound[packet.id] = message
        write(Write.Opens(key, message.entry, EntryKind.InboundPublish, "${packet.id}|${packet.text}")) {
            message.isStored = true
            handler += message
            if (message.mayBeAcked) send(Packet.PubRec(packet.id))
        }
    }

    private fun hand(message: In) {
        fate.moment()
        world.handledUnsaid += message.text
        world.handed += message.text
        note(message.entry, EntryNote.Handled) {
            world.handledUnsaid -= message.text
            message.isHandledStored = true
            if (message.isAckedWhenHandled) send(Packet.PubRec(message.id))
        }
        message.isHandled = true
        finish(message)
    }

    private fun finish(message: In) {
        if (message.isHandled && message.isReleased) note(message.entry, EntryNote.Over)
    }

    private companion object {
        const val MAX_PASSES = 1000
    }
}

/**
 * Three messages each way at QoS 2, on [medium], with the process dying as [first] says, then a second process that finishes what is
 * owed. Whatever the step it died at:
 * - every message of ours is at the broker once;
 * - every message of the broker is handed to the application, and a second time only when the process died after the application had
 *   it and before the store had "handled": no store can tell those two apart;
 * - the store is empty at the end.
 */
internal suspend fun exchangesSurvive(
    medium: StoreMedium,
    first: StoreFate,
    key: SessionKey,
    at: String,
) {
    val world = World()
    var unsaid = emptySet<String>()
    try {
        exchange(medium, first, key, world)
    } catch (_: ProcessDied) {
        unsaid = world.handledUnsaid.toSet()
        world.handledUnsaid.clear()
        exchange(medium, StoreFate.lives(), key, world)
    }
    assertEquals(world.toPublish, world.delivered.sorted(), "$at: what the broker has of ours")
    for (text in world.toReceive) {
        val times = world.handed.count { it == text }
        val allowed = if (text in unsaid) 1..2 else 1..1
        if (times !in allowed) fail("$at: '$text' was handed to the application $times times, not $allowed; all: ${world.handed}")
    }
    assertEquals(world.toReceive.toSet(), world.handed.toSet(), "$at: what the application got")
}

private suspend fun exchange(
    medium: StoreMedium,
    fate: StoreFate,
    key: SessionKey,
    world: World,
) {
    val run = StoreRun.open(medium, fate)
    val exchanges = Exchanges(run, fate, key, world)
    exchanges.resume()
    exchanges.untilNothingIsOwed()
    assertEquals(emptyList(), run.engine.replayed(key), "nothing is owed, so nothing is stored")
    run.engine.close()
}
