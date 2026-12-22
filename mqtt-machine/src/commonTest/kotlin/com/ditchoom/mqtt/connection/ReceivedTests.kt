@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.client.MqttMessagesUnread
import com.ditchoom.mqtt.client.MqttStoreFull
import com.ditchoom.mqtt.client.UnreadWhen
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Settlement
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Who answers for a received message: the server until it is handled, the store when it cannot be handled now, nobody once it is. The
 * storage answers when the test says so.
 */
abstract class ReceivedTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private suspend fun process(
        records: InMemoryRecords = InMemoryRecords(),
        memory: BufferFactory = BufferFactory.managed(),
        bounds: StoreBounds = StoreBounds.Unbounded,
        window: Int = 16,
    ): Process<C> = Process.open(proto, records, memory, bounds, window = window)

    private fun pub(
        delivery: Delivery,
        payload: String,
    ) = proto.publish(delivery, "t/a", payload)

    private fun ack(
        type: PacketType,
        id: Int,
    ) = proto.ack(type, id, 0).hex()

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    private fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

    private val Process<C>.handed get() = rig.inbound.ordered.map { it.second }

    private fun Process<C>.handled(index: Int) = rig.settle(rig.inbound.ordered[index].first)

    // ── the handler is ready ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aQos1MessageIsHandledThenAcknowledgedAndNothingIsWritten() =
        runTest {
            val p = process()
            p.rig.live()
            repeat(3) { p.feed(pub(q1(it + 1), "m$it")) }
            assertEquals(3, p.handed.size, "handed over at once")
            assertEquals("", p.rig.written(), "nothing is acknowledged before it is handled")
            repeat(3) { p.handled(it) }
            assertEquals((1..3).joinToString("") { ack(PacketType.PubAck, it) }, p.rig.written())
            assertEquals(emptyList(), p.writes)
        }

    /** The note before PUBREC ([MQTT-4.3.3-10]), and its end before PUBCOMP ([MQTT-4.3.3-12]); never the message. */
    @Test
    fun aQos2MessageCostsTheNoteOfItsIdentifierAndTheEndOfTheNote() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q2(7), "in"))
            assertEquals(1, p.handed.size)
            assertEquals(emptyList(), p.writes)
            p.handled(0)
            p.pass()
            assertEquals("", p.rig.written(), "PUBREC, and a repetition would be handled again after a restart")
            p.settle()
            assertEquals(ack(PacketType.PubRec, 7), p.rig.written())
            p.feed(proto.ack(PacketType.PubRel, 7, 0))
            assertEquals("", p.rig.written(), "PUBCOMP, and a restarted session would take the next message under 7 for this one")
            p.settle()
            assertEquals(ack(PacketType.PubComp, 7), p.rig.written())
            assertEquals(listOf("HandledIdentifier", "Over"), p.writes)
            assertEquals(1, p.engine.stored().size, "the session")
        }

    @Test
    fun aRestartedSessionDoesNotHandleANotedMessageAgain() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(1), "handled"))
            first.feed(pub(q2(2), "not handled"))
            first.handled(0)
            first.settle()

            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(1).redelivered(), "handled"))
            second.feed(pub(q2(2).redelivered(), "not handled"))
            assertEquals(listOf(pub(q2(2).redelivered(), "not handled").hex()), second.handed)
            assertEquals(ack(PacketType.PubRec, 1), second.rig.written())
            second.handled(0)
            second.settle()
            assertEquals(ack(PacketType.PubRec, 2), second.rig.written())
            for (id in 1..2) second.feed(proto.ack(PacketType.PubRel, id, 0))
            second.settle()
            assertEquals(1, second.engine.stored().size, "the session")
        }

    /** The window that is left, and the only one: after the handler, before its note. */
    @Test
    fun aMessageWhoseNoteWasNotStoredIsHandledAgainAfterARestart() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(1), "m"))
            assertEquals(1, first.handed.size)
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(1).redelivered(), "m"))
            assertEquals(1, second.handed.size)
        }

    /** [MQTT-4.6.0-3]. */
    @Test
    fun aPubRecThatNeedsNoNoteDoesNotOvertakeOneThatDoes() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(1), "handled"))
            first.handled(0)
            first.settle()
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(5), "new"))
            second.feed(pub(q2(1).redelivered(), "handled"))
            second.handled(0)
            second.pass()
            assertEquals("", second.rig.written())
            second.settle()
            assertEquals(ack(PacketType.PubRec, 5) + ack(PacketType.PubRec, 1), second.rig.written())
        }

    @Test
    fun aNewMessageUnderANotedIdentifierIsNotTakenForTheOneBefore() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(7), "old"))
            first.handled(0)
            first.settle()
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(7), "new"))
            assertEquals(listOf(pub(q2(7), "new").hex()), second.handed)
        }

    /** The handler ends while no link is up: the repetition is answered without it, also after a restart. */
    @Test
    fun aQos2MessageHandledAfterItsLinkIsNotedToo() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(1), "m"))
            first.rig.link.lose()
            first.rig.machines.places.settle(
                first.rig.inbound.ordered[0]
                    .first,
                Settlement.Done,
            )
            first.settle()
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(1).redelivered(), "m"))
            assertEquals(emptyList(), second.handed)
            assertEquals(ack(PacketType.PubRec, 1), second.rig.written())
        }

    // ── nobody has subscribed yet ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMessageNobodyReadsIsStoredThenAcknowledgedAndHandedOverWhenSomebodyDoes() =
        runTest {
            for ((delivery, answer) in listOf(q1(7) to PacketType.PubAck, q2(7) to PacketType.PubRec)) {
                val disk = InMemoryRecords()
                val first = process(disk)
                first.rig.live()
                first.rig.inbound.reception = Reception.Waits
                first.feed(pub(delivery, "in"))
                repeat(3) { first.pass() }
                assertEquals("", first.rig.written(), "$answer: the server answers for it until it is stored")
                first.settle()
                assertEquals(ack(answer, 7), first.rig.written())
                assertEquals(emptyList(), first.handed)

                val second = process(disk)
                second.rig.inbound.reception = Reception.Waits
                second.settle()
                second.rig.live(SessionPresent.Present)
                second.settle()
                assertEquals(emptyList(), second.handed)
                assertEquals(listOf(pub(delivery, "in").hex()), second.engine.packets(), "still there")
                second.rig.inbound.reception = Reception.Taken
                second.settle()
                assertEquals(listOf(pub(delivery, "in").hex()), second.handed)
                second.handled(0)
                second.settle()
                if (answer == PacketType.PubRec) {
                    second.feed(proto.ack(PacketType.PubRel, 7, 0))
                    second.settle()
                }
                assertEquals(1, second.engine.stored().size, "$answer: only the session is left")
            }
        }

    /** The identifier of a stored message is free after PUBREL, though nobody has read the message yet. */
    @Test
    fun anIdentifierTheServerLetGoOfNamesANewMessageAlsoAfterARestart() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.rig.inbound.reception = Reception.Waits
            first.feed(pub(q2(7), "old"))
            first.settle()
            first.rig.written()
            first.feed(proto.ack(PacketType.PubRel, 7, 0))
            first.settle()
            assertEquals(ack(PacketType.PubComp, 7), first.rig.written())
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(7).redelivered(), "new"))
            second.settle()
            assertEquals(listOf(pub(q2(7), "old").hex(), pub(q2(7).redelivered(), "new").hex()), second.handed)
        }

    @Test
    fun aMessageWhoseLinkEndsBeforeItIsStoredIsTheServersToSendAgain() =
        runTest {
            for (delivery in listOf(q1(7), q2(7))) {
                val p = process()
                p.rig.live()
                p.rig.inbound.reception = Reception.Waits
                p.feed(pub(delivery, "in"))
                p.rig.link.lose()
                p.settle()
                assertEquals(emptyList(), p.engine.packets())
                p.rig.inbound.reception = Reception.Taken
                p.rig.live(SessionPresent.Present)
                p.feed(pub(delivery.redelivered(), "in"))
                p.settle()
                assertEquals(1, p.handed.size, "$delivery")
            }
        }

    @Test
    fun theObserverHearsOfUnreadMessagesEachTimeTheirNumberDoubles() =
        runTest {
            val disk = InMemoryRecords()
            val p = process(disk)
            p.rig.live()
            p.rig.inbound.reception = Reception.Waits
            for (i in 1..9) {
                p.feed(pub(q1(i), "m$i"))
                p.settle()
            }
            assertEquals(listOf(1, 2, 4, 8), p.facts.filterIsInstance<MqttMessagesUnread>().map { it.messages })
            p.rig.machines.sessionOver(End.WeFinished)
            val last = p.facts.filterIsInstance<MqttMessagesUnread>().last()
            assertEquals(Triple(9, UnreadWhen.Closed, "t/a"), Triple(last.messages, last.moment, last.oldest.toString()))
            assertEquals(9, p.engine.packets().size, "nothing is dropped")
            val opened =
                process(disk)
                    .facts
                    .filterIsInstance<MqttMessagesUnread>()
                    .single()
            assertEquals(9 to UnreadWhen.Opened, opened.messages to opened.moment)
        }

    /** The server keeps it, and the observer is told once. */
    @Test
    fun aFullStoreLeavesAnUnreadMessageUnacknowledgedUntilThereIsRoom() =
        runTest {
            val p = process(bounds = StoreBounds(entries = 1, bytes = Long.MAX_VALUE))
            p.rig.live()
            p.rig.inbound.reception = Reception.Waits
            for (i in 1..3) p.feed(pub(q1(i), "m$i"))
            p.settle()
            assertEquals(ack(PacketType.PubAck, 1), p.rig.written())
            assertEquals(1, p.facts.filterIsInstance<MqttStoreFull>().size)
            p.rig.inbound.reception = Reception.Taken
            p.settle()
            assertEquals((1..3).map { pub(q1(it), "m$it").hex() }, p.handed, "in order, wherever each was")
            repeat(3) { p.handled(it) }
            p.settle()
            assertEquals(ack(PacketType.PubAck, 2) + ack(PacketType.PubAck, 3), p.rig.written())
            assertEquals(emptyList(), p.engine.packets())
        }

    @Test
    fun aNoteHasRoomInAFullStore() =
        runTest {
            val p = process(bounds = StoreBounds(entries = 0, bytes = 0))
            p.rig.live()
            p.feed(pub(q2(1), "m"))
            p.handled(0)
            p.settle()
            assertEquals(ack(PacketType.PubRec, 1), p.rig.written())
        }

    // ── a handler that is behind ────────────────────────────────────────────────────────────────────────────────────

    /** Six of a window of eight may be unacknowledged; what is over that goes into the store, oldest first, though its handler has it. */
    @Test
    fun aSlowHandlerDoesNotFillTheWindow() =
        runTest {
            val p = process(window = 8)
            p.rig.live()
            for (i in 1..6) p.feed(pub(q1(i), "m$i"))
            p.settle()
            assertEquals(emptyList(), p.writes)
            for (i in 7..8) p.feed(pub(q1(i), "m$i"))
            assertEquals("", p.rig.written())
            p.settle()
            assertEquals(ack(PacketType.PubAck, 1) + ack(PacketType.PubAck, 2), p.rig.written())
            assertEquals(listOf("InboundPublish", "InboundPublish"), p.writes)
            assertEquals(8, p.handed.size, "each is handed over once")
            repeat(8) { p.handled(it) }
            p.settle()
            assertEquals((3..8).joinToString("") { ack(PacketType.PubAck, it) }, p.rig.written())
            assertEquals(emptyList(), p.engine.packets())
            assertEquals(4, p.writes.size, "two messages and their ends")
        }

    /** The handler is done while its message is being stored: it is acknowledged once, and nothing of it stays. */
    @Test
    fun aHandlerThatEndsWhileItsMessageIsStoredAwayWins() =
        runTest {
            for (d in listOf<(Int) -> Delivery>(::q1, ::q2)) {
                val p = process(window = 4)
                p.rig.live()
                for (i in 1..4) p.feed(pub(d(i), "m$i"))
                assertEquals(listOf("InboundPublish"), p.writes)
                p.handled(0)
                p.settle()
                assertEquals(ack(if (d(1) == q1(1)) PacketType.PubAck else PacketType.PubRec, 1), p.rig.written())
                assertEquals(emptyList(), p.engine.packets())
            }
        }

    @Test
    fun aMessageStoredAwayFromASlowHandlerIsHandedOverAfterARestart() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk, window = 4)
            first.rig.live()
            for (i in 1..4) first.feed(pub(q2(i), "m$i"))
            first.settle()
            assertEquals(ack(PacketType.PubRec, 1), first.rig.written())
            val second = process(disk, window = 4)
            second.rig.live(SessionPresent.Present)
            second.settle()
            assertEquals(listOf(pub(q2(1), "m1").hex()), second.handed)
            second.feed(pub(q2(1).redelivered(), "m1"))
            second.settle()
            assertEquals(ack(PacketType.PubRec, 1), second.rig.written(), "a repetition is answered from the store")
            assertEquals(1, second.handed.size)
        }

    @Test
    fun aLinkThatEndsWhileAMessageIsStoredAwayLeavesItToTheServer() =
        runTest {
            val p = process(window = 4)
            p.rig.live()
            for (i in 1..4) p.feed(pub(q1(i), "m$i"))
            p.rig.link.lose()
            p.settle()
            assertEquals(emptyList(), p.engine.packets())
        }

    /** As the KDoc of [com.ditchoom.mqtt.client.MqttStore] says: more than three quarters, and never at one or two. */
    @Test
    fun everyWindowFromThreeOnIsRelieved() =
        runTest {
            for (window in 1..9) {
                val p = process(window = window)
                p.rig.live()
                for (i in 1..window) p.feed(pub(q1(i), "m$i"))
                p.settle()
                val stored = if (window <= 2) 0 else window - 3 * window / 4
                assertEquals((1..stored).joinToString("") { ack(PacketType.PubAck, it) }, p.rig.written(), "a window of $window")
                assertEquals(List(stored) { "InboundPublish" }, p.writes, "a window of $window")
            }
        }

    @Test
    fun aWindowOfOneIsOneMessageAtATimeAndNeverStored() =
        runTest {
            val p = process(window = 1)
            p.rig.live()
            p.feed(pub(q1(1), "m"))
            p.settle()
            assertEquals("", p.rig.written())
            assertEquals(emptyList(), p.writes)
        }

    /** The answer to a question means nothing after a restart, so it is never written, however slow whoever reads it is. */
    @Test
    fun whatEndsWithTheProcessIsNotStoredAway() =
        runTest {
            val p = process(window = 4)
            p.rig.live()
            p.rig.inbound.reception = Reception.TakenForNow
            for (i in 1..4) p.feed(pub(q1(i), "m$i"))
            p.settle()
            assertEquals(4, p.handed.size)
            assertEquals(emptyList(), p.writes)
        }

    // ── the store stops, the server forgets ─────────────────────────────────────────────────────────────────────────

    /** QoS 1 needs no store. A QoS 2 message could not be noted, so the server keeps it for the next session. */
    @Test
    fun withAStoppedStoreQos1GoesOnAndQos2IsLeftToTheServer() =
        runTest {
            val p = process(memory = FailingMemory(left = 1))
            p.rig.live()
            p.publish(com.ditchoom.mqtt.QoS.AtLeastOnce)
            p.settle()
            assertEquals(1, p.told.size)
            p.rig.written()
            for (i in 1..40) {
                p.feed(pub(q2(i), "q2"))
                p.feed(pub(q1(i + 40), "q1"))
                p.handled(i - 1)
            }
            p.settle()
            assertEquals(40, p.handed.size)
            assertEquals((41..80).joinToString("") { ack(PacketType.PubAck, it) }, p.rig.written())
            assertEquals(1, p.told.size, "the observer is told once")
            assertTrue(!p.rig.link.isEnded, "the link stays")
        }

    @Test
    fun aFreshSessionAtTheServerEndsTheNotesAndKeepsWhatWaits() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q2(1), "handled"))
            p.handled(0)
            p.settle()
            p.rig.inbound.reception = Reception.Waits
            p.feed(pub(q2(2), "waits"))
            p.settle()
            p.rig.link.lose()
            p.pass()
            p.rig.live(SessionPresent.Absent)
            p.settle()
            assertEquals(2, p.engine.stored().size, "the session and what waits")
            assertEquals(listOf(pub(q2(2), "waits").hex()), p.engine.packets())
        }

    @Test
    fun pubRelForAnUnknownIdentifierIsAnswered() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(proto.ack(PacketType.PubRel, 9, 0))
            assertEquals(ack(PacketType.PubComp, 9), p.rig.written(), "after a crash behind \"over\", PUBREL comes again")
        }
}

class Received311Test : ReceivedTests<Unit>(V311)

class Received5Test : ReceivedTests<DisconnectReason>(V5)
