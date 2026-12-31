package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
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
import kotlin.test.fail

/**
 * A QoS 2 publish returns at the server's PUBREC ("I have it"), not at PUBCOMP; the client finishes PUBREL and PUBCOMP alone,
 * across reconnects, and a tracked handle shows [PublishState.Completed] once PUBCOMP is in. Virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class Qos2ReturnsAtPubRecTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("q2/t")

    private fun ClientRig<C>.sentId(): Int = publishId(packets().single(), "q2/t")

    @Test
    fun aQoS2PublishReturnsAtPubRecAndTheHandleThenShowsCompleted() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val answer = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("two"), Confirmed.ExactlyOnce) }
            r.step()
            val id = r.sentId()
            r.feed(proto.ack(PacketType.PubRec, id, 0))
            assertIs<PublishResult.Acked>(answer(), "returned at PUBREC, before PUBCOMP")
            assertEquals("62", r.packets().single().substring(0, 2), "the client sends PUBREL by itself")
            r.feed(proto.ack(PacketType.PubComp, id, 0))
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    @Test
    fun aTrackedHandleSeesReceivedThenCompleted() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("two"), Confirmed.ExactlyOnce, Retain.NotRetained)
            r.step()
            val id = r.sentId()
            assertSame(PublishState.Open.Sent, handle.state.value)
            r.feed(proto.ack(PacketType.PubRec, id, 0))
            assertIs<PublishState.Open.Acked>(handle.state.value)
            r.packets()
            r.feed(proto.ack(PacketType.PubComp, id, 0))
            assertIs<PublishState.Ended.Completed>(handle.state.value)
        }

    @Test
    fun theLinkLostBetweenPubRecAndPubCompWithTheSessionKeptCompletesLater() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("two"), Confirmed.ExactlyOnce, Retain.NotRetained)
            r.step()
            val id = r.sentId()
            r.feed(proto.ack(PacketType.PubRec, id, 0))
            r.packets()
            r.link.lose()
            r.step()
            assertIs<PublishState.Open.Acked>(handle.state.value, "still owed its PUBCOMP")
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertEquals("62", r.packets().single().substring(0, 2), "PUBREL again, not the PUBLISH")
            r.feed(proto.ack(PacketType.PubComp, id, 0))
            assertIs<PublishState.Ended.Completed>(handle.state.value)
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun theLinkLostBetweenPubRecAndPubCompWithTheSessionLostSaysNotCompleted() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("two"), Confirmed.ExactlyOnce, Retain.NotRetained)
            r.step()
            val id = r.sentId()
            r.feed(proto.ack(PacketType.PubRec, id, 0))
            r.packets()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            val ended = assertIs<PublishState.Ended.NotCompleted>(handle.state.value)
            assertSame(SessionDiscarded, ended.why)
            assertIs<PublishResult.Acked>(handle.await(), "the broker did answer PUBREC")
            assertEquals(PublishCompletion.notCompleted(SessionDiscarded), handle.awaitCompletion())
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    @Test
    fun aQoS2MessageCannotBeTakenBackOnceWrittenNorAfterPubRec() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("two"), Confirmed.ExactlyOnce, Retain.NotRetained)
            r.step()
            val id = r.sentId()
            assertEquals(Cancellation.TooLate, handle.cancel())
            r.feed(proto.ack(PacketType.PubRec, id, 0))
            assertEquals(Cancellation.TooLate, handle.cancel())
            r.packets()
            r.feed(proto.ack(PacketType.PubComp, id, 0))
            assertIs<PublishState.Ended.Completed>(handle.state.value)
        }
}

class Mqtt311Qos2ReturnsAtPubRecTest : Qos2ReturnsAtPubRecTests<Unit>(V311)

class Mqtt5Qos2ReturnsAtPubRecTest : Qos2ReturnsAtPubRecTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)

/** 5.0 only: PUBREC carries a reason code, and 0x80 or more refuses the message. */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5PubRecRefusalTest {
    private val topic = TopicName.of("q2/t")

    @Test
    fun aPubRecWithAFailureCodeRefusesTheMessageAndNothingIsOwedAfterIt() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("two"), Confirmed.ExactlyOnce, Retain.NotRetained)
            r.step()
            val id = r.publishId(r.packets().single(), "q2/t")
            r.feed(V5.ack(PacketType.PubRec, id, 0x97)) // Quota exceeded
            val failed = assertIs<PublishState.Ended.Failed>(handle.state.value)
            assertIs<PublishRefused>(assertIs<PublishResult.Failed>(failed.result).why)
            assertEquals(emptyList(), r.packets(), "no PUBREL for a refused message")
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aCallerWaitingAtThePubRecDefaultGetsTheRefusal() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val answer = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("two"), Confirmed.ExactlyOnce) }
            r.step()
            val id = r.publishId(r.packets().single(), "q2/t")
            r.feed(V5.ack(PacketType.PubRec, id, 0x97))
            assertIs<PublishRefused>(assertIs<PublishResult.Failed>(answer()).why)
        }
}
