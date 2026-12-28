@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.FailingMemory
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.connection.notes
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.outcome.End
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** A message is found by its key in the run that published it and in the next, and taken back while it cannot have left. */
abstract class OutgoingAfterARestartTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val order = MessageKey.of(OrderKey(7, 4711), OrderKeyCodec)

    private suspend fun StoredClient<C>.publish(
        text: String,
        key: PublishKey,
        qos: Confirmed = Confirmed.ExactlyOnce,
    ) = rig.mqtt.publishTracked(TopicName.of("t"), payload(text), qos, key = key).also { rig.step() }

    private fun OutgoingPublish.text() =
        view({
            fail("gone")
        }) { it.hex().chunked(2).joinToString("") { b -> b.toInt(16).toChar().toString() } }

    private fun assertNothingOut(s: StoredClient<C>) {
        assertEquals(0, s.rig.mqtt.outgoingCount)
        assertEquals(0L, s.rig.mqtt.outgoingBytes)
        assertEquals(emptyList(), s.rig.mqtt.outgoing())
        assertEquals(
            0,
            s.rig.mqtt.core
                .unsettled(),
            "every place is free",
        )
    }

    @Test
    fun aMessageIsFoundByItsKeyAndTwoMayHaveTheSame() =
        runTest {
            val s = StoredClient.open(proto, this)
            s.rig.start()
            s.publish("a", order)
            s.publish("b", PublishKey.None)
            s.publish("c", MessageKey("text"))
            s.publish("d", order)
            assertEquals(
                listOf("a", "d"),
                s.rig.mqtt
                    .outgoing(order)
                    .map { it.text() }
                    .sorted(),
            )
            val key =
                assertIs<MessageKey>(
                    s.rig.mqtt
                        .outgoing(order)[0]
                        .key,
                )
            assertEquals(4711, assertIs<KeyRead.Value<OrderKey>>(key.read(OrderKeyCodec)).value.order)
            assertEquals(
                PublishKey.None,
                s.rig.mqtt
                    .outgoing()
                    .single { it.text() == "b" }
                    .key,
            )
        }

    @Test
    fun aMessageOfAnEarlierRunIsFoundAndTakenBack() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            for ((text, key) in listOf("a" to order, "b" to PublishKey.None, "c" to order)) first.publish(text, key)

            val second = StoredClient.open(proto, this, disk)
            second.rig.start()
            second.publish("d", order)
            assertEquals(4, second.rig.mqtt.outgoingCount)
            val found = second.rig.mqtt.outgoing(order)
            assertEquals(listOf("a", "c", "d"), found.map { it.text() })
            assertEquals(listOf(Origin.BeforeRestart, Origin.BeforeRestart, Origin.ThisRun), found.map { it.origin })
            assertEquals(Retraction.TakenBack, found[0].takeBack())
            assertEquals(OutgoingState.Over, found[0].state)
            assertEquals(Retraction.TooLate, found[0].takeBack())
            assertEquals(3, second.rig.mqtt.outgoingCount)
            second.answers()
            assertEquals(listOf("b", "c", "d"), second.texts())
            assertEquals(emptyList(), second.facts.filterIsInstance<MqttStoredPublishFailed>(), "the application knows")

            second.rig.reconnect(SessionPresent.Absent)
            second.answers()
            val sent = second.rig.packets()
            assertEquals(listOf("b", "c", "d"), sent.map(StoredClient.Companion::letter))
            assertEquals(setOf("34"), sent.map { it.take(2) }.toSet(), "for the first time: no DUP")
            for (p in sent) {
                val id = second.rig.publishId(p, "t")
                second.rig.feed(proto.ack(PacketType.PubRec, id, 0))
                second.answers()
                second.rig.feed(proto.ack(PacketType.PubComp, id, 0))
                second.answers()
            }
            assertNothingOut(second)
        }

    /** On a link, before its first write: a process that ends now must not have taken back what is on its way. */
    @Test
    fun aMessageThatMayHaveLeftIsNotTakenBackByALaterRun() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            first.publish("a", order)
            first.answers()
            first.rig.reconnect()
            assertEquals(emptyList(), first.rig.packets(), "written, and the store would still say that it never left")
            assertEquals(listOf("Leaving"), first.engine.notes().map { it.substringAfter(" ") })
            first.answers()
            assertEquals(1, first.rig.packets().size)

            val second = StoredClient.open(proto, this, disk)
            second.rig.start()
            val found =
                second.rig.mqtt
                    .outgoing(order)
                    .single()
            assertEquals(PublishState.Open.Written, assertIs<OutgoingState.Open>(found.state).state)
            assertEquals(Retraction.TooLate, found.takeBack())
            second.rig.reconnect(SessionPresent.Present)
            second.answers()
            assertEquals(
                "3c",
                second.rig
                    .packets()
                    .single()
                    .take(2),
                "sent again, with DUP",
            )
        }

    /** Published on a link: it left with its record, and no second record is written for it. */
    @Test
    fun aMessagePublishedOnALinkCostsOneRecordBeforeItIsSent() =
        runTest {
            val disk = InMemoryRecords()
            val s = StoredClient.open(proto, this, disk)
            s.rig.live()
            s.publish("a", order)
            s.answers()
            assertEquals(1, s.rig.packets().size)
            assertEquals(emptyList(), s.engine.notes())
            val second = StoredClient.open(proto, this, disk)
            second.rig.start()
            assertEquals(
                Retraction.TooLate,
                second.rig.mqtt
                    .outgoing(order)
                    .single()
                    .takeBack(),
            )
        }

    /** The store cannot note that they leave, so they stay where a later run finds them. */
    @Test
    fun messagesQueuedOfflineStayStoredWhenTheStoreStopsBeforeTheyLeave() =
        runTest {
            val disk = InMemoryRecords()
            val s = StoredClient.open(proto, this, disk, memory = FailingMemory(left = 2))
            s.rig.start()
            val handles = listOf(s.publish("a", order), s.publish("b", order))
            s.answers()
            // The session's own record is the third.
            s.rig.reconnect()
            s.answers()
            assertEquals(emptyList(), s.rig.packets())
            for (h in handles) assertIs<PublishResult.StillStored>(assertIs<PublishState.Ended.Failed>(h.state.value).result)
            assertEquals(1, s.told.size)
            assertEquals(
                2,
                StoredClient
                    .open(proto, this, disk)
                    .rig.mqtt.outgoingCount,
            )
        }

    /** The list is looked at while the message ends: a copy, or nothing. */
    @Test
    fun aMessageThatIsOverIsGone() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.live()
            first.publish("a", order, Confirmed.AtLeastOnce)
            first.answers()
            val second = StoredClient.open(proto, this, disk)
            second.rig.live(SessionPresent.Present)
            second.answers()
            val found =
                second.rig.mqtt
                    .outgoing()
                    .single()
            assertEquals("a", found.text())
            second.rig.feed(proto.ack(PacketType.PubAck, second.rig.publishId(second.rig.packets().single(), "t"), 0))
            second.answers()
            assertEquals("gone", found.view({ "gone" }) { "there" })
            assertNothingOut(second)
        }

    @Test
    fun theEndOfAClientLeavesItsRestoredMessagesInTheStore() =
        runTest {
            val disk = InMemoryRecords()
            val first = StoredClient.open(proto, this, disk)
            first.rig.start()
            first.publish("a", order)
            val second = StoredClient.open(proto, this, disk)
            second.rig.start()
            second.rig.mqtt.close()
            second.answers()
            assertEquals(0, second.rig.mqtt.outgoingCount)
            assertEquals(End.WeFinished, second.rig.closed?.last)
            assertEquals(listOf("a"), second.texts())
        }
}

class OutgoingAfterARestart311Test : OutgoingAfterARestartTests<Unit>(V311)

class OutgoingAfterARestart5Test : OutgoingAfterARestartTests<DisconnectReason>(V5)
