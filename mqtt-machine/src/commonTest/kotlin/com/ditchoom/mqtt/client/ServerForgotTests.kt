@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.notes
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A restarted client whose broker does not know the session any more. */
abstract class ServerForgotTests<C : Any> internal constructor(
    internal val proto: Proto<C>,
) {
    /** The packet identifier of the PUBLISH to t written as [packet]. */
    internal fun StoredClient<C>.id(packet: String) = rig.publishId(packet, "t")

    /** An earlier process that wrote a (QoS 1), b and c (QoS 2); the broker said of b that it has it. */
    internal suspend fun TestScope.left(): InMemoryRecords {
        val disk = InMemoryRecords()
        val first = StoredClient.open(proto, this, disk)
        first.rig.live()
        first.publish("a", Confirmed.AtLeastOnce)
        first.publish("b")
        first.publish("c")
        first.answers()
        first.rig.feed(proto.ack(PacketType.PubRec, first.id(first.rig.packets()[1]), 0))
        first.answers()
        return disk
    }

    private fun StoredClient<C>.lost() = facts.filterIsInstance<MqttSessionLost>()

    @Test
    fun everyMessageGoesOutAsANewOneInOrderAlsoOneTheBrokerHad() =
        runTest {
            val disk = left()
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Absent)
            s.answers()
            val sent = s.rig.packets()
            assertEquals(listOf("a", "b", "c"), sent.map(StoredClient.Companion::letter))
            assertEquals(listOf("32", "34", "34"), sent.map { it.take(2) }, "new messages: no DUP")
            assertEquals(3, s.lost().single().sentAgain)
        }

    /** "The server has it" was true of the server that forgot. After the next restart PUBREL alone would lose the message. */
    @Test
    fun theStoreForgetsWithTheServerThatItHadAMessage() =
        runTest {
            val disk = left()
            val second = StoredClient.open(proto, this, disk)
            second.rig.live(SessionPresent.Absent)
            second.answers()
            assertEquals(emptyList(), second.engine.notes())
            assertEquals(listOf("a", "c", "b"), second.texts(), "each once")
            val third = StoredClient.open(proto, this, disk)
            third.rig.live(SessionPresent.Present)
            third.answers()
            assertEquals(3, third.rig.packets().count { it.startsWith("3") }, "three PUBLISHes and no PUBREL")
        }

    @Test
    fun theObserverIsToldOnceAlsoWhenNothingIsSentAgain() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            first.answers()
            assertEquals(0, first.lost().size, "a first session is not a lost one")
            val s = StoredClient.open(proto, this, disk)
            s.rig.live(SessionPresent.Absent)
            s.answers()
            assertEquals(0, s.lost().single().sentAgain)
        }

    @Test
    fun aSessionThatIsStillThereIsNotCalledLost() =
        runTest {
            val s = StoredClient.open(proto, this, left())
            s.rig.live(SessionPresent.Present)
            s.answers()
            assertEquals(0, s.lost().size)
        }

    /** This run's callers are told themselves: it is not sent again behind their back. */
    @Test
    fun aMessageOfThisRunIsItsCallersToSendAgain() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.live()
            val handle = s.publish("a", Confirmed.AtLeastOnce)
            s.answers()
            s.rig.packets()
            s.rig.link.lose()
            s.answers()
            s.rig.clock.advance(60_000_000_000)
            s.rig.reconnect(SessionPresent.Absent)
            s.answers()
            assertEquals(emptyList(), s.rig.packets())
            assertIs<PublishResult.SentNoAck>(assertIs<PublishState.Ended.Failed>(handle.state.value).result)
            assertEquals(emptyList(), s.texts())
        }
}

class ServerForgot311Test : ServerForgotTests<Unit>(V311)

class ServerForgot5Test : ServerForgotTests<DisconnectReason>(V5) {
    /** Nobody waits for a stored message, so the observer hears that the broker did not take it. */
    @Test
    fun aStoredMessageTheBrokerRefusesIsTold() =
        runTest {
            val s = StoredClient.open(proto, this, left())
            s.rig.live(SessionPresent.Present)
            s.answers()
            val a = s.rig.packets().first { it.startsWith("3") }
            s.rig.feed(proto.ack(PacketType.PubAck, s.id(a), 0x97))
            s.answers()
            val failed = s.facts.filterIsInstance<MqttStoredPublishFailed>().single()
            assertEquals("t", failed.topic.toString())
            assertIs<PublishResult.Refused>(failed.result)
        }

    /** It names the message as the application named it, in the run before. */
    @Test
    fun itSaysWhichMessageByTheApplicationsKey() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            val key = MessageKey("order 7")
            first.rig.mqtt.publishTracked(TopicName.of("t"), ClientRig.payload("a"), Confirmed.AtLeastOnce, key = key)
            first.answers()
            val s = StoredClient.open(proto, this, disk)
            s.rig.start()
            s.answers()
            s.rig.reconnect(SessionPresent.Absent)
            s.answers()
            s.rig.feed(proto.ack(PacketType.PubAck, s.id(s.rig.packets().single()), 0x97))
            s.answers()
            val failed = s.facts.filterIsInstance<MqttStoredPublishFailed>().single()
            assertEquals<PublishKey>(key, failed.key)
            assertEquals(true, "topic=t, key=MessageKey(7 B)" in failed.toString(), "its size, not its content: $failed")
        }
}
