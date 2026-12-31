@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.FailingMemory
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.packets
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A question is not kept beyond its process: whoever waits for the answer ends with it. */
class RequestsWithAStoreTests {
    private val StoredClient<DisconnectReason>.mqtt5 get() = rig.mqtt as Mqtt5<*>

    private suspend fun TestScope.client(
        disk: InMemoryRecords = InMemoryRecords(),
        memory: BufferFactory = BufferFactory.managed(),
    ) = StoredClient.open(V5, this, disk, memory)

    private fun StoredClient<DisconnectReason>.ask(qos: Confirmed): RequestHandle<String> =
        mqtt5.requestTracked(TopicName.of("q/t"), payload("question"), qos, RequestRig::text).also { rig.step() }

    /** The client asked once, and its reply topic is granted. */
    private suspend fun TestScope.asked(
        qos: Confirmed,
        disk: InMemoryRecords = InMemoryRecords(),
    ): Pair<StoredClient<DisconnectReason>, RequestHandle<String>> {
        val s = client(disk)
        s.rig.live()
        val handle = s.ask(qos)
        s.answers()
        s.rig.feed(V5.subAck(s.rig.listId(s.rig.packets().single()), QoS.AtLeastOnce))
        return s to handle
    }

    private fun RequestHandle<String>.result() = assertIs<RequestState.Ended<String>>(state.value).result

    @Test
    fun neitherAQos1QuestionNorTheReplySubscriptionIsStored() =
        runTest {
            val (s, handle) = asked(Confirmed.AtLeastOnce)
            val q = RequestRig.questionIn(s.rig.packets().single())
            assertEquals(1, s.engine.stored().size, "the session")
            s.rig.feed(
                RequestRig.publishWith(
                    ClientRig.q1(100),
                    q.responseTopic,
                    "answer",
                    com.ditchoom.mqtt.wire.PublishProperties.None.withCorrelationData(
                        com.ditchoom.mqtt.BinaryProperty
                            .Present(RequestRig.fromHex(q.correlation)),
                    ),
                ),
            )
            s.answers()
            assertEquals("answer", assertIs<RequestResult.Response<String>>(handle.result()).value)
            assertEquals(1, s.engine.stored().size)
        }

    /** The broker may hold the identifier, and would take the next message under it for a repetition: only that is remembered. */
    @Test
    fun ofAQos2QuestionOnlyTheIdentifierIsStoredAndARestartedSessionFreesIt() =
        runTest {
            val disk = InMemoryRecords()
            val (first, _) = asked(Confirmed.ExactlyOnce, disk)
            assertEquals(emptyList(), first.rig.packets(), "it waits until the identifier is stored")
            first.answers()
            val id = RequestRig.questionIn(first.rig.packets().single()).id
            assertEquals(1, first.engine.stored { it == EntryKind.SentIdentifier }.size)
            assertEquals(emptyList(), first.engine.packets())

            val second = client(disk)
            second.rig.start()
            second.publish("m")
            second.answers()
            second.rig.reconnect(SessionPresent.Present)
            second.answers()
            val written = second.rig.packets()
            assertEquals(second.rig.ack(PacketType.PubRel, id), written.first())
            assertEquals(listOf("m"), written.drop(1).map(StoredClient.Companion::letter), "the question is not asked again")
            assertEquals(false, second.rig.publishId(written[1], "t") == id)
            second.rig.feed(V5.ack(PacketType.PubComp, id, 0x92))
            second.answers()
            assertEquals(0, second.engine.stored { it == EntryKind.SentIdentifier }.size)
        }

    @Test
    fun aQuestionTakenBackIsNotSentAtOnce() =
        runTest {
            for (qos in listOf(Confirmed.AtLeastOnce, Confirmed.ExactlyOnce)) {
                val (s, _) = asked(Confirmed.AtLeastOnce)
                s.rig.link.lose()
                s.answers()
                val handle = s.ask(qos)
                assertEquals(Cancellation.Cancelled, handle.cancel())
                assertIs<RequestResult.NotSent>(handle.result(), "$qos: no store to wait for")
            }
        }

    @Test
    fun aClientThatEndsSaysNotSentOrSentNoAckNeverStillStored() =
        runTest {
            for (qos in listOf(Confirmed.AtLeastOnce, Confirmed.ExactlyOnce)) {
                val (s, _) = asked(Confirmed.AtLeastOnce)
                s.rig.packets()
                val written = s.ask(qos)
                s.answers()
                assertEquals(1, s.rig.packets().size)
                s.rig.link.lose()
                s.rig.step()
                val queued = s.ask(qos)
                s.rig.mqtt.close()
                s.answers()
                assertIs<RequestResult.SentNoAck>(written.result(), "$qos")
                assertIs<RequestResult.NotSent>(queued.result(), "$qos")
            }
        }

    /** A question at QoS 1 needs nothing of the store. */
    @Test
    fun aStoppedStoreStopsOnlyQos2Questions() =
        runTest {
            val s = client(memory = FailingMemory(left = 1))
            s.rig.live()
            s.publish("stops it")
            val one = s.ask(Confirmed.AtLeastOnce)
            s.answers()
            s.rig.feed(V5.subAck(s.rig.listId(s.rig.packets().single()), QoS.AtLeastOnce))
            s.answers()
            assertEquals(1, s.rig.packets().size)
            assertIs<RequestState.Open>(one.state.value)
            val two = s.ask(Confirmed.ExactlyOnce)
            s.answers()
            assertIs<StoreIsStopped>(assertIs<RequestResult.NotSent>(two.result()).why)
        }
}
