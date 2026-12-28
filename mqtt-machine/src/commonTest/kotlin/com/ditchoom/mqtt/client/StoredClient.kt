@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.connection.session
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.SessionObserved
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertIs

/** A client over a store whose storage answers when the test says so. */
internal class StoredClient<C : Any> private constructor(
    val rig: ClientRig<C>,
    private val records: Records.In,
    val engine: MqttStoreEngine,
    private val waiting: ArrayDeque<Pair<Place, Settlement>>,
    val facts: List<Fact>,
) {
    val told: List<MqttStoreStopped> get() = facts.filterIsInstance<MqttStoreStopped>()

    /** The storage answers everything until there is nothing more to say. */
    fun answers() {
        rig.step()
        while (waiting.isNotEmpty()) {
            while (waiting.isNotEmpty()) {
                val (place, how) = waiting.removeFirst()
                val _ = records.settle(place, how)
            }
            rig.step()
        }
    }

    /** The storage answers what it was given so far, each answer only if [reaches] says that the process lives to hear it. */
    fun settle(reaches: () -> Boolean) {
        while (waiting.isNotEmpty()) {
            val (place, how) = waiting.removeFirst()
            if (!reaches()) return
            val _ = records.settle(place, how)
        }
        rig.step()
    }

    /** The storage settles [place] itself, as [how]: it is answered with the others. */
    fun settle(
        place: Place,
        how: Settlement,
    ): Settle {
        waiting.addLast(place to how)
        return Settle.Settled
    }

    suspend fun publish(
        text: String,
        qos: Confirmed = Confirmed.ExactlyOnce,
    ) = rig.mqtt.publishTracked(TopicName.of("t"), payload(text), qos).also { rig.step() }

    /** The last letter of each stored message, in order. */
    suspend fun texts(): List<String> = engine.packets().map { hex -> letter(hex) }

    companion object {
        fun letter(packet: String): String =
            packet
                .takeLast(2)
                .toInt(16)
                .toChar()
                .toString()

        suspend fun <C : Any> open(
            proto: Proto<C>,
            scope: TestScope,
            disk: InMemoryRecords = InMemoryRecords(),
            memory: BufferFactory = BufferFactory.managed(),
            bounds: StoreBounds = StoreBounds.Unbounded,
            settings: MqttSettings = MqttSettings.Default,
            around: (MqttStoreEngine) -> MqttStoreEngine = { it },
            clientMemory: BufferFactory = BufferFactory.managed(),
            /** The wall clock, in milliseconds. */
            wall: () -> Long = { 0 },
            warnAt: WarnAt = WarnAt.ThreeQuarters,
            maxPerPass: Int = Int.MAX_VALUE,
            reads: (Clock) -> Clock = { it },
            connect311: (Mqtt311Connect) -> Mqtt311Connect = { it },
        ): StoredClient<C> {
            val waiting = ArrayDeque<Pair<Place, Settlement>>()
            val settler =
                PlaceSettler { place, how ->
                    waiting.addLast(place to how)
                    Settle.Settled
                }
            val engine = around(assertIs<StoreOpening.Opened>(InMemoryStore(memory, bounds, maxPerPass, disk).open(settler)).engine)
            val facts = ArrayList<Fact>()
            // What the session itself tells (its state) comes from a thread of its own; everything of MQTT's is told on the test's.
            val observer = Observer { if (it is Fact && it !is SessionObserved) facts += it }
            val watch = Watch.of(observer, InlineDrains)
            val records =
                Records.In(engine, STORE_KEY, { StoredAt(wall()) }, watch, Where.Session("client"), engine.session(clientMemory), warnAt)
            val rig =
                ClientRig(
                    proto,
                    scope,
                    settings.withObserver(observer),
                    automatic = true,
                    memory = clientMemory,
                    records = records,
                    reads = reads,
                    connect311 = connect311,
                )
            return StoredClient(rig, records, engine, waiting, facts)
        }
    }
}
