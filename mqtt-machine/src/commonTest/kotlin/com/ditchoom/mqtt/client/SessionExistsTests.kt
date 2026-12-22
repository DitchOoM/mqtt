@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.FailingMemory
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.session
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The store remembers that the session exists, and what it is subscribed to, also when it holds no message. The storage answers when the test says so. */
abstract class SessionExistsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = TopicFilter.of("t")

    /** CONNECT's Clean Session (3.1.1) or Clean Start (5.0) flag of the next link. */
    private fun StoredClient<C>.connect(present: SessionPresent): Boolean {
        rig.step()
        rig.link = rig.transport.open()
        val connect = rig.link.writtenHex()
        rig.feed(proto.connAck(present, 0xFFFF))
        return connect.substring(18, 20).toInt(16) and 0b10 != 0
    }

    private fun TestScope.reader(
        of: StoredClient<C>,
        qos: QoS = QoS.AtLeastOnce,
        into: MutableList<String> = ArrayList(),
    ) = backgroundScope.launch {
        of.rig.mqtt.subscribe(filter, qos) { readEach { into += it.payload.hex() } }
    }

    private suspend fun StoredClient<C>.subscriptions() = engine.stored { it == EntryKind.Subscription }.size

    private fun StoredClient<C>.grant(qos: QoS = QoS.AtLeastOnce) {
        val packets = rig.packets()
        for (p in packets) if (p.startsWith("8")) rig.feed(proto.subAck(rig.listId(p), qos))
        answers()
    }

    @Test
    fun aSessionThatHoldsNothingIsResumedAfterARestart() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            first.connect(SessionPresent.Absent)
            first.answers()
            assertTrue(!StoredClient.open(proto, this, disk).also { it.rig.start() }.connect(SessionPresent.Present))
        }

    /** Nothing was accepted, so the broker holds nothing of this client. */
    @Test
    fun aSessionNoBrokerEverAcceptedDoesNotExist() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            first.rig.dial()
            first.answers()
            assertEquals(emptyList(), first.engine.stored())
        }

    @Test
    fun aSubscriptionIsStoredBeforeItIsAskedFor() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            reader(s)
            repeat(3) { s.rig.step() }
            assertEquals(emptyList(), s.rig.packets(), "asked for, and a restarted session would not know it")
            assertEquals(1, s.subscriptions())
            s.answers()
            assertEquals(1, s.rig.packets().size)
        }

    @Test
    fun aSubscriptionTheReaderLeftIsForgottenOnceTheBrokerSaysSo() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            val reader = reader(s)
            s.answers()
            s.grant()
            reader.cancel()
            s.answers()
            assertEquals(1, s.subscriptions(), "the broker may still hold it")
            s.rig.feed(proto.unsubAck(s.rig.listId(s.rig.packets().single())))
            s.answers()
            assertEquals(0, s.subscriptions())
        }

    @Test
    fun aRefusedSubscriptionIsForgotten() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            reader(s)
            s.answers()
            s.rig.feed(proto.subAckRaw(s.rig.listId(s.rig.packets().single()), 0x80))
            s.answers()
            assertEquals(0, s.subscriptions())
        }

    /** The one it had is held until the broker answered for the new one, and one is left. */
    @Test
    fun aRaisedSubscriptionReplacesTheStoredOne() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            reader(s)
            s.answers()
            s.grant()
            reader(s, QoS.ExactlyOnce)
            s.answers()
            assertEquals(2, s.subscriptions())
            s.grant(QoS.ExactlyOnce)
            assertEquals(
                QoS.ExactlyOnce,
                s.engine
                    .session()
                    .subscriptions
                    .single()
                    .what.qos,
            )
        }

    @Test
    fun closeLeavesTheSessionAndItsSubscriptionsAtTheBrokerAndInTheStore() =
        runTest {
            val disk = InMemoryRecords()
            val s = StoredClient.open(proto, this, disk)
            s.rig.live()
            reader(s)
            s.answers()
            s.grant()
            s.rig.mqtt.close()
            s.answers()
            assertEquals(listOf("e000"), s.rig.packets(), "neither UNSUBSCRIBE nor an expiry of 0")
            s.rig.link.finish()
            s.answers()
            assertEquals(
                ForgetOutcome.MayRemain(WhyRemains.KeptAsAsked),
                s.facts
                    .filterIsInstance<MqttSessionLeft>()
                    .single()
                    .outcome,
                "and 3.1.1 makes no clean connection that would wipe it",
            )
            assertEquals(1, s.subscriptions())
        }

    /** The broker lost the session: the filters nobody of this process has asked for yet are asked for all the same. */
    @Test
    fun theFiltersOfTheEarlierProcessAreAskedForAgainWhenTheBrokerForgotThem() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            reader(first)
            first.answers()
            val asked = first.rig.packets().single()
            first.rig.feed(proto.subAck(first.rig.listId(asked), QoS.AtLeastOnce))
            first.answers()

            val second = StoredClient.open(proto, this, disk)
            second.rig.live(SessionPresent.Absent)
            second.answers()
            val again = second.rig.packets().single()
            assertEquals(asked.drop(8), again.drop(8), "the same filter, options and identifier")
            second.rig.feed(proto.subAck(second.rig.listId(again), QoS.AtLeastOnce))
            second.answers()
            assertEquals(1, second.subscriptions())
        }

    /** Whether the broker ever took the earlier SUBSCRIBE is not known, so the first reader's is written, with what it asks for. */
    @Test
    fun theFirstReaderAfterARestartAsksForItsFilterAnew() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            reader(first)
            first.answers()
            // It dies before the SUBSCRIBE reached the broker.
            val second = StoredClient.open(proto, this, disk)
            second.rig.live(SessionPresent.Present)
            val got = ArrayList<String>()
            val reader = reader(second, QoS.ExactlyOnce, got)
            second.answers()
            assertEquals(1, second.rig.packets().size)
            assertEquals(2, second.subscriptions())
            reader.cancel()
        }

    @Test
    fun aStoppedStoreRefusesASubscription() =
        runTest {
            val s = StoredClient.open(proto, this, memory = FailingMemory(left = 1))
            s.rig.live()
            val answer = backgroundScope.launchAnswer { s.rig.mqtt.subscribe(filter, QoS.AtLeastOnce) { awaitCancellation() } }
            s.answers()
            assertIs<StoreUnavailable>(assertIs<SubscribeResult.NotSubscribed>(answer()).why)
            assertEquals(emptyList(), s.rig.packets())
        }

    /** A message arrives for a filter by the identifier it had in the earlier process. */
    @Test
    fun aSubscriptionKeepsItsIdentifierOverARestart() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            reader(first)
            first.answers()
            first.grant()
            val id =
                first.engine
                    .session()
                    .subscriptions
                    .single()
                    .what.id
            val second = StoredClient.open(proto, this, disk)
            second.rig.live(SessionPresent.Present)
            backgroundScope.launch { second.rig.mqtt.subscribe(TopicFilter.of("other"), QoS.AtLeastOnce) { awaitCancellation() } }
            reader(second)
            second.answers()
            val ids =
                second.engine
                    .session()
                    .subscriptions
                    .associate { it.what.filter.toString() to it.what.id }
            assertEquals(id, ids["t"])
            assertTrue(ids["other"] != id)
        }
}

class SessionExists311Test : SessionExistsTests<Unit>(V311)

class SessionExists5Test : SessionExistsTests<DisconnectReason>(V5)
