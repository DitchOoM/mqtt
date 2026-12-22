@file:OptIn(MqttEngineApi::class, com.ditchoom.mqtt.MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

/** The next run of a client with a store, played by a test that is the broker, the storage and the application. Virtual time. */
abstract class KeptSessionBench<C : Any> internal constructor(
    internal val proto: Proto<C>,
) {
    internal fun window(messages: Int) = MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(messages))

    internal fun TestScope.reads(
        of: StoredClient<C>,
        filter: String,
        into: MutableList<String> = ArrayList(),
    ) = backgroundScope
        .launch {
            of.rig.mqtt.subscribe(TopicFilter.of(filter), QoS.ExactlyOnce) { readEach { into += StoredClient.letter(it.payload.hex()) } }
        }.also {
            of.answers()
            grants(of)
        }

    internal fun grants(of: StoredClient<C>) {
        for (p in of.rig.packets()) if (p.startsWith("8")) of.rig.feed(proto.subAck(of.rig.listId(p), QoS.ExactlyOnce))
        of.answers()
    }

    internal fun StoredClient<C>.arrives(
        delivery: Delivery,
        topic: String,
        text: String,
    ) {
        rig.publishIn(delivery, topic, text)
        answers()
    }

    internal fun StoredClient<C>.goes() {
        rig.mqtt.close()
        answers()
        rig.link.finish()
        answers()
    }

    /** A run that subscribed to [filters], and is gone. */
    internal suspend fun TestScope.subscribed(vararg filters: String): InMemoryRecords {
        val disk = InMemoryRecords()
        val first = StoredClient.open(proto, this, disk)
        first.rig.live()
        for (filter in filters) reads(first, filter)
        first.goes()
        return disk
    }

    /** The next run, connected to a server that kept the session. */
    internal suspend fun TestScope.next(
        disk: InMemoryRecords,
        bounds: StoreBounds = StoreBounds.Unbounded,
        settings: MqttSettings = MqttSettings.Default,
        around: (MqttStoreEngine) -> MqttStoreEngine = { it },
        wall: () -> Long = { 0 },
        warnAt: WarnAt = WarnAt.ThreeQuarters,
        maxPerPass: Int = Int.MAX_VALUE,
    ): StoredClient<C> {
        val s =
            StoredClient.open(
                proto,
                this,
                disk,
                bounds = bounds,
                settings = settings,
                around = around,
                wall = wall,
                warnAt = warnAt,
                maxPerPass = maxPerPass,
            )
        s.rig.live(SessionPresent.Present)
        s.answers()
        s.rig.packets()
        return s
    }

    internal fun StoredClient<C>.kept(filter: String) =
        rig.mqtt.kept
            .subscriptions()
            .singleOrNull { it.filter.toString() == filter }

    internal fun UnreadMessages.count(): Int = if (this is UnreadMessages.Of) messages else 0

    /** Asks for the drop, lets the store answer, and gives the result. */
    internal fun TestScope.drops(
        of: StoredClient<C>,
        filter: String,
    ): DropResult {
        val answer =
            backgroundScope.launchAnswer {
                of.rig.mqtt.kept
                    .drop(TopicFilter.of(filter))
            }
        of.answers()
        return answer()
    }

    internal suspend fun StoredClient<C>.subscriptionsStored(): Int = engine.stored { it == EntryKind.Subscription }.size
}
