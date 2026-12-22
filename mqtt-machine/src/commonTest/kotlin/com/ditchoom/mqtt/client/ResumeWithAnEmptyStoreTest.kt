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
 * ([MQTT-4.1.0-1]); the client's half are its unfinished QoS 1 and 2 messages (§3.1.2.4). A store that was emptied holds no half, so the
 * broker's is wiped (Clean Session = 1, [MQTT-3.1.2-6]) and not resumed ([MQTT-3.1.2-4]).
 */
class ResumeWithAnEmptyStoreTest {
    private suspend fun TestScope.open(disk: InMemoryRecords) =
        StoredClient.open(V311, this, disk, connect311 = { it.withSessionPolicy(SessionPolicy.AlwaysResume) })

    /** What a broker keeps of the QoS 2 messages it got: until PUBREL a PUBLISH under the same identifier is a repetition ([MQTT-4.3.3-2]). */
    private class Broker {
        private val held = HashSet<Int>()
        private var session = SessionPresent.Absent
        val delivered = ArrayList<String>()

        fun connected(link: MachineHarness): SessionPresent {
            val isClean = link.writtenHex().substring(18, 20).toInt(16) and 0b10 != 0
            if (isClean) held.clear()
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
            second.connects(broker)
            second.publish("b")
            second.answers()
            broker.take(second.rig, second.rig.packets().single())
            assertEquals(listOf("a", "b"), broker.delivered)
        }

    /** The store has the client's half: it is resumed, and nothing is wiped. */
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
        }
}
