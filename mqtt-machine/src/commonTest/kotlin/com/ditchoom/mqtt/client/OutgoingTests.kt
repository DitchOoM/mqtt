package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [Mqtt.outgoing]: the QoS 1/2 publishes not finished, as a snapshot, with a count and bytes that need no list. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class OutgoingTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private suspend fun ClientRig<C>.queue(
        topic: String,
        text: String,
        qos: QoS = QOS1,
    ) = mqtt.core.publish(TopicName.of(topic), payload(text), qos, Retain.NotRetained, Until.Placed)

    private fun OutgoingPublish.text(): String = view({ "gone" }) { it.readText(it.remaining(), Charset.UTF8) }

    @Test
    fun nothingIsListedBeforeAnyPublish() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            assertEquals(emptyList(), r.mqtt.outgoing())
            assertEquals(0, r.mqtt.outgoingCount)
            assertEquals(0L, r.mqtt.outgoingBytes)
        }

    @Test
    fun aQueuedQos1PublishIsListedWithItsFacts() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.clock.advance(5_000_000_000)
            r.queue("t/a", "hello")
            val listed = r.mqtt.outgoing().single()
            assertEquals("t/a", listed.topic.toString())
            assertEquals(QOS1, listed.qos)
            assertEquals(5, listed.payloadSize)
            assertEquals(5_000_000_000, listed.since.raw)
            assertSame(Origin.ThisRun, listed.origin)
            assertEquals(OutgoingState.Open(PublishState.Open.Queued), listed.state)
            assertEquals("hello", listed.text())
            assertEquals(1, r.mqtt.outgoingCount)
            assertTrue(r.mqtt.outgoingBytes > 5, "the whole packet is counted: ${r.mqtt.outgoingBytes}")
        }

    @Test
    fun qos0IsNeverListed() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.mqtt.publishAtMostOnce(TopicName.of("t/a"), payload("zero"))
            assertEquals(0, r.mqtt.outgoingCount)
            assertEquals(emptyList(), r.mqtt.outgoing())
        }

    @Test
    fun aPublishLeavesTheListWhenItIsAnswered() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.queue("t/a", "hello")
            val listed = r.mqtt.outgoing().single()
            r.reconnect()
            val id = r.publishId(r.packets().single(), "t/a")
            assertEquals(OutgoingState.Open(PublishState.Open.Written), listed.state)
            r.feed(proto.ack(PacketType.PubAck, id, 0))
            assertEquals(OutgoingState.Over, listed.state)
            assertEquals(emptyList(), r.mqtt.outgoing())
            assertEquals(0, r.mqtt.outgoingCount)
            assertEquals(0L, r.mqtt.outgoingBytes)
        }

    @Test
    fun aQueuedPublishCanBeTakenBack() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.queue("t/a", "hello")
            val listed = r.mqtt.outgoing().single()
            assertEquals(Retraction.TakenBack, listed.takeBack())
            assertEquals(0, r.mqtt.outgoingCount)
            assertEquals(0L, r.mqtt.outgoingBytes)
            assertEquals(emptyList(), r.mqtt.outgoing())
            assertEquals(OutgoingState.Over, listed.state)
            assertEquals(Retraction.TooLate, listed.takeBack())
            r.reconnect()
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun aHandleNeverShowsAnotherMessageAfterItsPooledOpWasReused() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.queue("t/a", "first")
            val old = r.mqtt.outgoing().single()
            r.reconnect()
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(proto.ack(PacketType.PubAck, id, 0))
            // The pooled op is free: the next publish takes it.
            r.queue("t/b", "second one")
            val now = r.mqtt.outgoing().single()
            assertEquals("t/b", now.topic.toString())
            assertEquals("second one", now.text())
            assertEquals(OutgoingState.Over, old.state)
            assertEquals("gone", old.text())
            assertEquals(Retraction.TooLate, old.takeBack())
            assertEquals(OutgoingState.Open(PublishState.Open.Written), now.state)
        }

    @Test
    fun theCountAndTheBytesFollowSeveralPublishes() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.queue("t/a", "one")
            val one = r.mqtt.outgoingBytes
            r.queue("t/b", "two")
            r.queue("t/c", "three", QoS.ExactlyOnce)
            assertEquals(3, r.mqtt.outgoingCount)
            assertEquals(3, r.mqtt.outgoing().size)
            assertTrue(r.mqtt.outgoingBytes > 2 * one)
        }

    @Test
    fun aListedPublishNamesItsStateAfterTheLinkWroteIt() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.queue("t/a", "hello", QoS.ExactlyOnce)
            r.reconnect()
            val listed = r.mqtt.outgoing().single()
            assertIs<OutgoingState.Open>(listed.state)
            assertEquals(OutgoingState.Open(PublishState.Open.Written), listed.state)
        }
}

class Mqtt311OutgoingTest : OutgoingTests<Unit>(V311)

class Mqtt5OutgoingTest : OutgoingTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
