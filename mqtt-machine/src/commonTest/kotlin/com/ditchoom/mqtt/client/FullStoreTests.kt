@file:OptIn(MqttEngineApi::class, com.ditchoom.mqtt.MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A store that is full, or nearly: the ways out that its facts name are open, and they name what fills it. */
abstract class FullStoreTests<C : Any> internal constructor(
    proto: Proto<C>,
) : KeptSessionBench<C>(proto) {
    private suspend fun TestScope.full(): StoredClient<C> {
        val s = next(subscribed("old"), StoreBounds(entries = 3, bytes = Long.MAX_VALUE), window(8))
        for (i in 1..4) s.arrives(q1(i), "old", "$i")
        assertTrue(s.facts.any { it is MqttStoreFull }, "full: ${s.facts}")
        s.rig.packets()
        return s
    }

    /** What [MqttStoreFull] says: subscribe and read. As it was subscribed before, at another QoS, and by another filter. */
    @Test
    fun aFullStoreIsEmptiedByAReaderHoweverItSubscribes() =
        runTest {
            for ((filter, qos) in listOf("old" to QoS.ExactlyOnce, "old" to QoS.AtLeastOnce, "#" to QoS.AtLeastOnce)) {
                val s = full()
                val got = ArrayList<String>()
                val result =
                    backgroundScope.async {
                        s.rig.mqtt.subscribe(TopicFilter.of(filter), qos) { readEach { got += StoredClient.letter(it.payload.hex()) } }
                    }
                s.answers()
                grants(s)
                assertTrue(!result.isCompleted, "$filter at $qos: it reads")
                if (filter == "old") assertEquals(listOf("1", "2", "3", "4"), got, "$filter at $qos")
                s.arrives(q1(5), "elsewhere/x", "5")
                if (filter == "#") assertEquals("5", got.last(), "a filter that is new is not refused either")
            }
        }

    /** It is held as it is asked for: nothing is written, so SUBSCRIBE does not wait for the storage. */
    @Test
    fun aSubscriptionThatIsKeptAsItIsAskedForGetsNoSecondRecord() =
        runTest {
            val disk = subscribed("t")
            repeat(3) {
                val s = next(disk)
                backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { } } }
                s.rig.step()
                assertEquals(
                    "82",
                    s.rig
                        .packets()
                        .single()
                        .take(2),
                    "asked for again, and without a wait",
                )
                assertEquals(1, s.subscriptionsStored())
            }
        }

    /** The process ends each time between the SUBSCRIBE that raises the QoS and its answer: the records do not pile up. */
    @Test
    fun subscriptionsThatWereNeverAnsweredDoNotPileUpInTheStore() =
        runTest {
            val disk = subscribed("t")
            repeat(6) { round ->
                val s = next(disk)
                assertEquals(1, s.subscriptionsStored(), "round $round")
                val qos = if (round % 2 == 0) QoS.AtLeastOnce else QoS.ExactlyOnce
                backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t"), qos) { readEach { } } }
                s.answers()
                assertEquals(2, s.subscriptionsStored(), "round $round: what the server holds, and what it was asked for")
            }
        }

    /** Once per crossing, again after the store fell clearly below and crossed anew, and once when a run opens above the mark. */
    @Test
    fun theWarningComesAgainAfterAFallAndAtOpen() =
        runTest {
            val disk = subscribed("old", "older")
            val bounds = StoreBounds(entries = 9, bytes = Long.MAX_VALUE)
            val s = next(disk, bounds, warnAt = WarnAt.Half)

            fun warnings() = s.facts.count { it is MqttStoreNearlyFull }
            for (i in 1..4) s.arrives(q1(i), "old", "a")
            assertEquals(0, warnings(), "four of nine")
            s.arrives(q1(5), "old", "a")
            assertEquals(1, warnings(), "five")
            val got = ArrayList<String>()
            reads(s, "old", got)
            assertEquals(5, got.size)
            for (i in 6..9) s.arrives(q1(i), "older", "b")
            assertEquals(1, warnings(), "fell to none, and four again")
            s.arrives(q1(10), "older", "b")
            assertEquals(2, warnings(), "five again: told again")
            s.goes()
            val third = StoredClient.open(proto, this, disk, bounds = bounds, warnAt = WarnAt.Half)
            third.rig.live(SessionPresent.Present)
            third.answers()
            val atOpen = third.facts.filterIsInstance<MqttStoreNearlyFull>().single()
            assertEquals("older", assertIs<MostUnread.Filter>(atOpen.most).filter.toString())
        }

    /** Four messages of topics below t/ whose reader looked and left, and one that the kept "other" is for. */
    private suspend fun TestScope.abandoned(): InMemoryRecords {
        val disk = subscribed("t/#", "other")
        val s = next(disk)
        for (i in 1..4) s.arrives(q1(i), "t/$i", "$i")
        s.arrives(q1(5), "other", "5")
        backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t/#"), QoS.ExactlyOnce) { } }
        s.answers()
        grants(s)
        s.rig.feed(proto.unsubAck(s.rig.listId(s.rig.packets().single { it.startsWith("a2") })))
        s.answers()
        s.goes()
        return disk
    }

    @Test
    fun aStoreFilledByWhatNoSubscriptionIsForSaysSoAndNamesTheOldestTopic() =
        runTest {
            val s =
                StoredClient.open(
                    proto,
                    this,
                    abandoned(),
                    bounds = StoreBounds(entries = 6, bytes = Long.MAX_VALUE),
                    warnAt = WarnAt.Half,
                )
            s.rig.live(SessionPresent.Present)
            s.answers()
            val most =
                s.facts
                    .filterIsInstance<MqttStoreNearlyFull>()
                    .single()
                    .most
            assertIs<MostUnread.Unclaimed>(most)
            assertEquals("t/1" to 4, most.oldest.toString() to most.unread.messages)
            assertEquals(
                4 to 5,
                s.rig.mqtt.kept.unclaimed
                    .count() to
                    s.rig.mqtt.kept.unread
                        .count(),
            )
        }

    @Test
    fun whatNoSubscriptionIsForIsDeletedAndNothingElse() =
        runTest {
            val disk = abandoned()
            val s = next(disk)
            val asked =
                List(2) {
                    backgroundScope.async {
                        s.rig.mqtt.kept
                            .deleteUnclaimed()
                    }
                }
            s.rig.step()
            assertTrue(asked.none { it.isCompleted }, "answered once it is stored")
            s.answers()
            for (answer in asked) assertEquals(4, assertIs<UnclaimedResult.Deleted>(answer.await()).messages, "both callers")
            assertSame(UnreadMessages.None, s.rig.mqtt.kept.unclaimed)
            assertEquals(1, s.kept("other")!!.unread.count())
            val again =
                backgroundScope.async {
                    s.rig.mqtt.kept
                        .deleteUnclaimed()
                }
            s.answers()
            assertSame(UnclaimedResult.NoneWaited, again.await())
            assertEquals(emptyList(), s.rig.packets(), "the server has nothing to do with it")
            assertEquals(listOf("5"), StoredClient.open(proto, this, disk).texts())
        }

    /** A message that a handler has is the handler's, though its subscription is gone. */
    @Test
    fun aMessageThatAReaderTookIsNotUnclaimed() =
        runTest {
            val s = next(abandoned())
            assertEquals(
                4,
                s.rig.mqtt.kept.unclaimed
                    .count(),
            )
            val got = ArrayList<String>()
            val reader = reads(s, "t/+", got)
            assertEquals(listOf("1", "2", "3", "4"), got)
            assertSame(UnreadMessages.None, s.rig.mqtt.kept.unclaimed)
            reader.cancel()
            s.answers()
            assertEquals(
                1,
                s.rig.mqtt.kept.unread
                    .count(),
            )
        }

    /**
     * The server had taken a message, and forgot it with the session. It is sent as a new one, and that is noted though the store is full: a
     * process that ends right after sends it again, instead of saying PUBREL for a message the server never saw.
     */
    @Test
    fun aMessageTheServerForgotIsSentAgainByTheNextRunAlsoWhenTheStoreIsFull() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            first.publish("a")
            first.answers()
            val id = first.rig.publishId(first.rig.packets().single(), "t")
            first.rig.feed(proto.ack(PacketType.PubRec, id, 0))
            first.answers()
            assertEquals(listOf(first.rig.ack(PacketType.PubRel, id)), first.rig.packets())

            val second = StoredClient.open(proto, this, disk, bounds = StoreBounds(entries = 1, bytes = Long.MAX_VALUE))
            second.rig.live(SessionPresent.Absent)
            second.answers()
            assertEquals(
                "34",
                second.rig
                    .packets()
                    .single()
                    .take(2),
                "sent as a new message",
            )
            assertEquals(1, second.engine.packets().size)

            val third = StoredClient.open(proto, this, disk)
            third.rig.live(SessionPresent.Present)
            third.answers()
            assertEquals(
                "3c",
                third.rig
                    .packets()
                    .single()
                    .take(2),
                "PUBLISH again, not PUBREL",
            )
        }
}

class FullStore311Test : FullStoreTests<Unit>(V311)

class FullStore5Test : FullStoreTests<DisconnectReason>(V5)
