@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.text.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.Availability
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.SubscriptionIdentifiers
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.PublishProperties
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A 5.0 PUBLISH from the broker carrying [ids] as its Subscription Identifiers (§3.3.2.3.8). */
internal fun publishWithIds(
    delivery: Delivery,
    topic: String,
    payload: String,
    vararg ids: Int,
): ReadBuffer =
    bytes {
        Mqtt5Publish.encodeInto(
            it,
            delivery,
            Retain.NotRetained,
            topic,
            PublishProperties.None.withSubscriptionIdentifiers(SubscriptionIdentifiers.of(ids)),
            payload.toReadBuffer(),
        )
    }

/** A CONNACK that says Subscription Identifiers Available is 0 (§3.2.2.3.12). */
internal fun connAckWithoutSubscriptionIds(): ReadBuffer =
    bytes {
        Mqtt5ConnAck(
            SessionPresent.Absent,
            ReasonCode.Success,
            ConnAckProperties.None
                .withReceiveMaximum(ReceiveMaximum.of(0xFFFF))
                .withSubscriptionIdentifiers(Availability.NotAvailable),
        ).encodeInto(it)
    }

/**
 * M12: one Subscription Identifier per broker filter, and an inbound PUBLISH routed by the identifiers it carries; by its
 * topic when it carries none or the server cannot do identifiers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionIdTests {
    private val all = TopicFilter.of("a/#")
    private val third = TopicFilter.of("a/+/c")

    private fun ClientRig<*>.subscribes(): List<String> = packets().filter { it.startsWith("82") }

    /** The Subscription Identifier a SUBSCRIBE packet carries, 0 when it carries none (small identifiers, one length byte). */
    private fun idOf(packet: String): Int {
        val properties = packet.substring(8, 10).toInt(16)
        if (properties == 0) return 0
        check(packet.substring(10, 12) == "0b") { "Subscription Identifier property expected: $packet" }
        return packet.substring(12, 14).toInt(16)
    }

    /** Subscribes to [filter] and answers its SUBACK; the identifier its SUBSCRIBE carried comes with the stream. */
    private suspend fun ClientRig<*>.subscribedWithId(
        scope: TestScope,
        filter: TopicFilter,
    ): Pair<MqttSubscription, Int> {
        val answer = scope.backgroundScope.launchAnswer { mqtt.core.subscribe(MqttSubscribe(filter, QOS1)) }
        step()
        val sub = subscribes().single()
        val id = idOf(sub)
        feed(V5.subAck(listId(sub), QOS1))
        return answer().fold({ it }, { error("refused: $it") }) to id
    }

    /** The link drops and the client's backoff runs out: the next dial is waiting for the test to open it. */
    private fun ClientRig<*>.loseTheLink() {
        link.lose()
        step()
        clock.advance(60_000_000_000)
        step()
    }

    private fun TestScope.reading(sub: MqttSubscription): MutableList<String> {
        val seen = ArrayList<String>()
        backgroundScope.launch { sub.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
        return seen
    }

    /** MQTT 5.0 §3.8.2.1.2 (identifier 1..268,435,455 on SUBSCRIBE), §3.8.4 [MQTT-3.8.4-3] (the same filter replaces the old subscription). */
    @Test
    fun eachBrokerFilterHasItsOwnIdentifierAndAFilterHasOneWhateverItsReaders() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (_, one) = r.subscribedWithId(this, all)
            val (_, two) = r.subscribedWithId(this, third)
            assertTrue(one in 1..268_435_455 && two in 1..268_435_455, "ids are 1..268,435,455 (§3.8.2.1.2): $one, $two")
            assertNotEquals(one, two)
            // A second reader of a filter holds the same broker subscription: no SUBSCRIBE, so no second identifier.
            val again = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(all, QOS1)) }
            r.step()
            assertEquals(emptyList(), r.packets())
            again()
        }

    /** MQTT 5.0 §3.3.2.3.8: the PUBLISH carries the identifier of each subscription it matched; the client looks it up. */
    @Test
    fun aPublishIsRoutedByTheIdentifierItCarriesNotByItsTopic() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (sub, id) = r.subscribedWithId(this, TopicFilter.of("a/b"))
            val seen = reading(sub)
            r.step()
            // Its topic matches no filter held; its identifier names the filter: the identifier decides.
            r.feed(publishWithIds(q1(1), "elsewhere/x", "by id", id))
            assertEquals(listOf("by id"), seen)
            assertEquals(0L, r.mqtt.unmatched)
            assertEquals(listOf(r.ack(PacketType.PubAck, 1)), r.packets())
        }

    /** MQTT 5.0 §3.3.4 [MQTT-3.3.4-3]: overlapping subscriptions, one copy carrying every identifier. */
    @Test
    fun aSingleCopyCarryingTwoIdentifiersReachesEachOverlappingFilterOnce() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (a, idA) = r.subscribedWithId(this, all)
            val (b, idB) = r.subscribedWithId(this, third)
            val seenA = reading(a)
            val seenB = reading(b)
            r.step()
            r.feed(publishWithIds(q1(1), "a/x/c", "single", idA, idB))
            assertEquals(listOf("single"), seenA)
            assertEquals(listOf("single"), seenB)
            assertEquals(listOf(r.ack(PacketType.PubAck, 1)), r.packets(), "one acknowledgement, after both handlers")
        }

    /** MQTT 5.0 §3.3.4 [MQTT-3.3.4-2, -5]: overlapping subscriptions, one copy per subscription, each with its own identifier. */
    @Test
    fun oneCopyPerSubscriptionReachesEachFilterOnlyItsOwnCopy() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (a, idA) = r.subscribedWithId(this, all)
            val (b, idB) = r.subscribedWithId(this, third)
            val seenA = reading(a)
            val seenB = reading(b)
            r.step()
            // The topic matches both filters. Matching by topic would give each reader both copies; the identifiers do not.
            r.feed(publishWithIds(q1(1), "a/x/c", "for a", idA))
            r.feed(publishWithIds(q1(2), "a/x/c", "for b", idB))
            assertEquals(listOf("for a"), seenA)
            assertEquals(listOf("for b"), seenB)
            assertEquals(listOf(r.ack(PacketType.PubAck, 1), r.ack(PacketType.PubAck, 2)), r.packets())
        }

    @Test
    fun everyReaderOfAFilterGetsAMessageItsIdentifierNames() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (first, id) = r.subscribedWithId(this, all)
            val second = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(all, QOS1)) }
            r.step()
            val other = second().fold({ it }, { error("refused: $it") })
            val seenFirst = reading(first)
            val seenOther = reading(other)
            r.step()
            r.feed(publishWithIds(q1(1), "a/b", "both", id))
            assertEquals(listOf("both"), seenFirst)
            assertEquals(listOf("both"), seenOther)
        }

    /** MQTT 5.0 §3.3.2.3.8: the property is optional; without it the client falls back to matching the topic against the filters (§4.7). */
    @Test
    fun aPublishThatCarriesNoIdentifierIsMatchedByItsTopic() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (a, _) = r.subscribedWithId(this, all)
            val (b, _) = r.subscribedWithId(this, third)
            val seenA = reading(a)
            val seenB = reading(b)
            r.step()
            r.publishIn(q1(1), "a/x/c", "plain")
            assertEquals(listOf("plain"), seenA)
            assertEquals(listOf("plain"), seenB)
        }

    /** MQTT 5.0 §3.3.2.3.8 / §4.3.2: an identifier the client holds no filter for is unmatched, still acknowledged. */
    @Test
    fun anIdentifierNoFilterHoldsIsUnmatchedAndAcknowledged() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (a, id) = r.subscribedWithId(this, all)
            val seen = reading(a)
            r.step()
            r.feed(publishWithIds(q1(1), "a/b", "stale", id + 100))
            assertEquals(emptyList(), seen)
            assertEquals(1L, r.mqtt.unmatched)
            assertEquals(listOf(r.ack(PacketType.PubAck, 1)), r.packets())
        }

    @Test
    fun aRetiredIdentifierInFlightIsUnmatchedNotGivenToAnotherFilter() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (a, idA) = r.subscribedWithId(this, all)
            val (b, _) = r.subscribedWithId(this, third)
            val seenB = reading(b)
            r.step()
            val left = backgroundScope.launchAnswer { a.unsubscribe() }
            r.step()
            r.feed(V5.unsubAck(r.listId(r.packets().single())))
            left().fold({ }, { error("unsubscribe failed: $it") })
            // The broker's last copy for the filter just given up, its topic matching the one still held.
            r.feed(publishWithIds(q1(1), "a/x/c", "late", idA))
            assertEquals(emptyList(), seenB)
            assertEquals(1L, r.mqtt.unmatched)
        }

    /** MQTT 5.0 §3.2.2.3.12 Subscription Identifiers Available = 0: the client sends none, and matches by topic. */
    @Test
    fun withoutIdentifiersAvailableNoSubscribeCarriesOneAndPublishesAreMatchedByTopic() =
        runTest {
            val r = ClientRig(V5, this)
            r.live(connAck = connAckWithoutSubscriptionIds())
            val (a, idA) = r.subscribedWithId(this, all)
            val (b, idB) = r.subscribedWithId(this, third)
            assertEquals(0, idA, "Subscription Identifiers Available = 0: none may be sent (§3.2.2.3.12)")
            assertEquals(0, idB)
            val seenA = reading(a)
            val seenB = reading(b)
            r.step()
            r.publishIn(q1(1), "a/x/c", "by topic")
            assertEquals(listOf("by topic"), seenA)
            assertEquals(listOf("by topic"), seenB)
        }

    @Test
    fun aFreshSessionAsksAgainWithTheSameIdentifiers() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val (_, idA) = r.subscribedWithId(this, all)
            val (_, idB) = r.subscribedWithId(this, third)
            r.loseTheLink()
            r.reconnect(SessionPresent.Absent)
            val first = r.subscribes().single()
            r.feed(V5.subAck(r.listId(first), QOS1))
            val second = r.subscribes().single()
            r.feed(V5.subAck(r.listId(second), QoS.AtLeastOnce))
            assertEquals(setOf(idA, idB), setOf(idOf(first), idOf(second)))
        }

    /** MQTT 5.0 §3.2.2.3.12 is per CONNACK, so per link. */
    @Test
    fun theLinkAfterOneThatLackedIdentifiersCarriesThemAgain() =
        runTest {
            val r = ClientRig(V5, this)
            r.live(connAck = connAckWithoutSubscriptionIds())
            val (_, none) = r.subscribedWithId(this, all)
            assertEquals(0, none)
            r.loseTheLink()
            r.reconnect(SessionPresent.Absent)
            val again = r.subscribes().single()
            assertTrue(idOf(again) > 0, "this link's CONNACK allows identifiers: $again")
        }
}
