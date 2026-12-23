@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 3.1.1 with [SessionPolicy.AlwaysResume] and a store. Session state is what both sides keep for as long as the session lasts
 * ([MQTT-4.1.0-1]); the client's half are its unfinished QoS 1 and 2 messages (§3.1.2.4). A store that was emptied holds no half, and the
 * server still holds the identifiers of the QoS 2 messages it got (until PUBREL a PUBLISH of the same identifier is a repetition,
 * [MQTT-4.3.3-2]). The session is not wiped for that: it is taken over, and PUBREL for each identifier the client may use is sent and
 * answered with PUBCOMP ([MQTT-4.3.3-3]) before the first PUBLISH, so the queued messages and subscriptions stay.
 */
class ResumeWithAnEmptyStoreTest {
    private suspend fun TestScope.open(disk: InMemoryRecords) =
        StoredClient.open(V311, this, disk, connect311 = { it.withSessionPolicy(SessionPolicy.AlwaysResume) })

    /**
     * What a broker keeps of the QoS 2 messages it got: until PUBREL a PUBLISH under the same identifier is a repetition ([MQTT-4.3.3-2]).
     * A PUBREL is answered with PUBCOMP whether it knows the identifier or not ([MQTT-4.3.3-3]).
     */
    private class Broker {
        val held = HashSet<Int>()
        private var session = SessionPresent.Absent
        val delivered = ArrayList<String>()

        /** How many connections asked for a clean session: each one ends the session, with what it queued. */
        var wipes = 0
            private set

        fun connected(link: MachineHarness): SessionPresent {
            val isClean = link.writtenHex().substring(18, 20).toInt(16) and 0b10 != 0
            if (isClean) {
                held.clear()
                wipes++
            }
            return (if (isClean) SessionPresent.Absent else session).also {
                session =
                    if (isClean) SessionPresent.Absent else SessionPresent.Present
            }
        }

        fun take(
            rig: ClientRig<Unit>,
            publish: String,
        ): Int {
            val id = rig.publishId(publish, "t")
            if (held.add(id)) delivered += StoredClient.letter(publish)
            return id
        }

        /** Answers each PUBREL of [packets] with PUBCOMP; the identifiers it was told to release. */
        fun answers(
            rig: ClientRig<Unit>,
            packets: List<String>,
        ): List<Int> {
            val ids = packets.filter { it.startsWith("62") }.map { it.substring(4, 8).toInt(16) }
            for (id in ids) {
                held.remove(id)
                rig.feed(V311.ack(PacketType.PubComp, id, 0))
            }
            return ids
        }
    }

    /** Dials until the client stays on its link; what it wrote there. */
    private fun StoredClient<Unit>.connects(broker: Broker): List<String> {
        rig.start()
        answers()
        while (true) {
            rig.link = rig.transport.open()
            rig.feed(V311.connAck(broker.connected(rig.link), 0xFFFF))
            answers()
            val written = rig.packets()
            if (written.none { it.startsWith("e0") }) return written
            rig.link.finish()
            answers()
        }
    }

    @Test
    fun aMessageOfTheNewSessionIsNotTakenForOneOfTheDiscardedSession() =
        runTest {
            val broker = Broker()
            val first = open(InMemoryRecords())
            first.connects(broker)
            first.publish("a")
            first.answers()
            broker.take(first.rig, first.rig.packets().single())
            // The process ends, and the application discards the session: its store is empty.
            val second = open(InMemoryRecords())
            val written = second.connects(broker)
            assertEquals(1, second.rig.transport.dials, "one connection: the session is taken over, not wiped")
            assertEquals(0, broker.wipes, "no connection asked for a clean session")
            second.publish("b")
            second.answers()
            val before = second.rig.packets()
            assertEquals(emptyList(), before.filter { it.startsWith("3") }, "no PUBLISH goes out before every identifier is released")
            val released = broker.answers(second.rig, written + before)
            assertEquals((1..SLOTS).toList(), released)
            second.answers()
            val sent = second.rig.packets().single { it.startsWith("3") }
            broker.take(second.rig, sent)
            assertEquals(listOf("a", "b"), broker.delivered)
        }

    /** The store has the client's half: it is resumed, and nothing is released or wiped. */
    @Test
    fun aSessionTheStoreHasIsResumed() =
        runTest {
            val broker = Broker()
            val disk = InMemoryRecords()
            val first = open(disk)
            first.connects(broker)
            first.publish("a")
            first.answers()
            val id = broker.take(first.rig, first.rig.packets().single())
            val second = open(disk)
            val again = second.connects(broker).single { it.startsWith("3") }
            assertEquals(1, second.rig.transport.dials)
            broker.take(second.rig, again)
            second.rig.feed(V311.ack(PacketType.PubRec, id, 0))
            second.answers()
            assertEquals(listOf("a"), broker.delivered)
            assertEquals(0, broker.wipes, "no connection asked for a clean session")
        }

    private companion object {
        /** The packet identifiers of a client with the default limits: 1 024 places. */
        const val SLOTS = 1024
    }
}
