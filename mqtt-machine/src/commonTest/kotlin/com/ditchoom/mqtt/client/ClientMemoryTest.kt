package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.TopicAlias
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.PublishProperties
import com.ditchoom.testkit.strictNoManagedCopies
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Everything the client keeps of its own is made in the memory its transport answers, and given back: a subscription's
 * filter is encoded once when it subscribes and released when it is unsubscribed (or the session ends); a Topic Alias
 * mapping lives as long as the link and the deliveries that name it. The transport is given a strict factory
 * (`strictNoManagedCopies`), so a managed-to-native copy anywhere on the way would fail the test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientMemoryTest {
    // A length no other buffer of the session has.
    private val filterText = "audit/filter/with/a/length/of/its/own/#"
    private val filterBytes = filterText.length
    private val topicText = "audit/filter/with/a/length/of/its/own/x"

    private fun memory(): Pair<AuditedMemory, BufferFactory> = AuditedMemory(BufferFactory.Default).let { it to it.strictNoManagedCopies() }

    @Test
    fun aFilterIsMadeOnceInTheInjectedMemoryAndGivenBackWhenUnsubscribed() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V311, this, memory = strict)
            r.live()
            assertEquals(0, audit.live(filterBytes))
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of(filterText), QOS1))
            assertEquals(1, audit.live(filterBytes), "the filter's bytes are in the injected memory, once")
            val made = audit.made
            // Routing compares the frame's bytes to those bytes: nothing is made per message.
            r.publishIn(q1(5), topicText, "hello")
            assertEquals(made, audit.made, "nothing is made to route a message: the frame's bytes meet the filter's")
            assertEquals(1, audit.live(filterBytes))
            val answer = backgroundScope.launchAnswer { sub.unsubscribe() }
            r.step()
            assertEquals(0, audit.live(filterBytes), "the filter's bytes went back when UNSUBSCRIBE left")
            val unsub = r.packets().last()
            r.feed(V311.unsubAck(r.listId(unsub)))
            answer().fold({ it }, { error("refused: $it") })
            assertEquals(0, audit.live(filterBytes))
        }

    @Test
    fun aFilterIsGivenBackWhenTheSessionEnds() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V311, this, memory = strict)
            r.live()
            r.subscribed(MqttSubscribe(TopicFilter.of(filterText), QOS1))
            assertEquals(1, audit.live(filterBytes))
            r.mqtt.close()
            r.step()
            r.link.finish()
            r.step()
            assertEquals(0, audit.live(filterBytes), "closing the session gives every filter back")
        }

    @Test
    fun aSharedFilterIsMatchedByWhatFollowsItsGroup() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V5, this, memory = strict)
            r.live()
            val shared = "\$share/g/$filterText"
            r.subscribed(MqttSubscribe(TopicFilter.of(shared), QOS1))
            assertEquals(1, audit.live(filterBytes), "only what follows the group is kept for routing")
            assertEquals(0, audit.live(shared.length))
        }

    @Test
    fun aPublishIsEncodedIntoTheInjectedMemoryAndNothingIsKeptOfItsTopic() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V311, this, memory = strict)
            r.live()
            val made = audit.made
            val live = audit.live
            val answer = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(TopicName.of(topicText), payload("one")) }
            r.step()
            assertSame(Qos0PublishResult.Sent, answer())
            assertTrue(r.packets().single().contains(topicText.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16) }))
            // The topic is encoded straight into the outgoing bytes: nothing of its own is made. The one buffer made is the
            // queue's own bytes for the payload (the caller's buffer is not read after publish returns), kept for the next message.
            assertEquals(made + 1, audit.made, "one buffer: the queue's own bytes for the message")
            assertEquals(live + 1, audit.live, "kept by the pooled publish for the next one")
            val again = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(TopicName.of(topicText), payload("two")) }
            r.step()
            assertSame(Qos0PublishResult.Sent, again())
            assertEquals(made + 1, audit.made, "the next message reuses them: nothing more is made")
        }

    private fun aliased(
        topic: String,
        alias: Int,
    ): ReadBuffer =
        bytes {
            Mqtt5Publish.encodeInto(
                it,
                Delivery.AtMostOnce,
                Retain.NotRetained,
                topic,
                PublishProperties.None.withTopicAlias(TopicAlias.of(alias)),
                "p".toReadBuffer(),
            )
        }

    @Test
    fun anAliasMappingIsMadeInTheInjectedMemoryAndGivenBackWithTheLink() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V5, this, topicAliasMaximum = 4, memory = strict)
            r.live()
            r.feed(aliased(topicText, 2))
            assertEquals(1, audit.live(topicText.length), "the mapped name is in the injected memory")
            r.feed(aliased(topicText, 2))
            assertEquals(1, audit.live(topicText.length), "the same name again keeps the mapping")
            r.link.lose()
            r.step()
            assertEquals(0, audit.live(topicText.length), "the link's end gives the mapping back")
        }

    @Test
    fun aDeliveryHoldingAMappingKeepsItAcrossARemapAndTheLastHolderGivesItBack() =
        runTest {
            val (audit, strict) = memory()
            val r = ClientRig(V5, this, topicAliasMaximum = 4, memory = strict)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("#"), QoS.AtMostOnce))
            r.feed(aliased(topicText, 2))
            assertEquals(1, audit.live(topicText.length))
            // The alias now means another topic: the first mapping is held by the queued delivery only.
            val other = "audit/other/topic/of/another/size"
            r.feed(aliased(other, 2))
            assertEquals(1, audit.live(topicText.length), "the queued delivery still holds the first mapping")
            assertEquals(1, audit.live(other.length))
            val seen = ArrayList<String>()
            val read = backgroundScope.launchAnswer { sub.read { seen += it.topic.toString() } }
            r.step()
            read().fold({ it }, { error("ended: $it") })
            assertEquals(listOf(topicText), seen)
            assertEquals(0, audit.live(topicText.length), "the handler returned: the last holder gave it back")
            r.link.lose()
            r.step()
            assertEquals(1, audit.live(other.length), "the link ended, but the queued delivery of the second mapping still holds it")
            val second = backgroundScope.launchAnswer { sub.read { seen += it.topic.toString() } }
            r.step()
            second().fold({ it }, { error("ended: $it") })
            assertEquals(listOf(topicText, other), seen)
            assertEquals(0, audit.live(other.length), "its handler returned: nothing holds it ${audit.describe()}")
        }
}
