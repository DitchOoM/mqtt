@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What a review of the client's store found, each forced. */
abstract class StoreReviewFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** A store may answer for several passes at once (a sync that finished), at the end of a pass of the lane: more notes than the window has places. */
    @Test
    fun everyPubRecLeavesOnceWhenManyNotesAreAnsweredTogether() =
        runTest {
            val unanswered = ArrayDeque<Place>()
            var answersAt = 1
            lateinit var records: Records.In
            val settler =
                PlaceSettler { place, _ ->
                    unanswered.addLast(place)
                    Settle.Settled
                }
            val memory = BufferFactory.managed()
            val inner = assertIs<StoreOpening.Opened>(InMemoryStore(memory).open(settler)).engine
            val engine =
                object : MqttStoreEngine by inner {
                    override fun endOfPass() {
                        inner.endOfPass()
                        if (unanswered.size < answersAt) return
                        while (unanswered.isNotEmpty()) {
                            val _ = records.settle(unanswered.removeFirst(), Settlement.Done)
                        }
                    }
                }
            records = Records.In(engine, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("client"), StoredSession.Empty)
            val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(2))
            val rig = ClientRig(proto, this, settings, automatic = true, memory = memory, records = records)
            rig.live()
            val got = ArrayList<String>()
            backgroundScope.launch {
                rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { got += StoredClient.letter(it.payload.hex()) } }
            }
            rig.step()
            for (p in rig.packets()) if (p.startsWith("8")) rig.feed(proto.subAck(rig.listId(p), QoS.ExactlyOnce))
            rig.step()
            rig.packets()
            answersAt = 3
            for ((at, text) in listOf("a", "b", "c").withIndex()) rig.publishIn(q2(at + 1), "t", text)
            answersAt = 1
            rig.step()
            assertEquals(listOf("a", "b", "c"), got)
            assertEquals((1..3).map { rig.ack(PacketType.PubRec, it) }, rig.packets())
        }
}

class StoreReviewFindings311Test : StoreReviewFindingsTests<Unit>(V311)

class StoreReviewFindings5Test : StoreReviewFindingsTests<DisconnectReason>(V5)
