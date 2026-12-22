@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Everything the session tells the server waits for the store, and a restarted session knows what it owes. The storage answers when the test says so. */
abstract class LedgerTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private suspend fun process(
        records: InMemoryRecords = InMemoryRecords(),
        memory: BufferFactory = BufferFactory.managed(),
        bounds: StoreBounds = StoreBounds.Unbounded,
    ): Process<C> = Process.open(proto, records, memory, bounds)

    private fun pub(
        delivery: Delivery,
        payload: String,
    ) = proto.publish(delivery, "t/a", payload)

    private fun ack(
        type: PacketType,
        id: Int,
        reason: Int = 0,
    ) = proto.ack(type, id, reason)

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    private fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

    // ── PUBREL ──────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun pubRelWaitsUntilItIsStoredThatTheServerHasTheMessage() =
        runTest {
            val p = process()
            p.rig.live()
            val op = p.publish(QoS.ExactlyOnce)
            p.settle()
            p.rig.written()
            p.feed(ack(PacketType.PubRec, op.packetId))
            repeat(3) { p.pass() }
            assertEquals("", p.rig.written(), "PUBREL, and a restarted session would send the PUBLISH again")
            assertEquals(listOf("2 PeerHasIt"), p.engine.notes())
            p.settle()
            assertEquals(ack(PacketType.PubRel, op.packetId).hex(), p.rig.written())
        }

    @Test
    fun aRestartedSessionSendsPubRelAndNotThePublishOnceTheServerHasTheMessage() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            val a = first.publish(QoS.ExactlyOnce, "a")
            val b = first.publish(QoS.ExactlyOnce, "b")
            first.settle()
            first.feed(ack(PacketType.PubRec, a.packetId))
            first.settle()

            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.settle()
            assertEquals(
                ack(PacketType.PubRel, a.packetId).hex() + pub(q2(b.packetId).redelivered(), "b").hex(),
                second.rig.written(),
            )
        }

    @Test
    fun aPubRecOfTheLinkBeforeIsAnsweredOnTheNextOnce() =
        runTest {
            val p = process()
            p.rig.live()
            val op = p.publish(QoS.ExactlyOnce)
            p.settle()
            p.feed(ack(PacketType.PubRec, op.packetId))
            p.rig.link.lose()
            p.pass()
            p.rig.live(SessionPresent.Present)
            assertEquals("", p.rig.written())
            p.settle()
            assertEquals(ack(PacketType.PubRel, op.packetId).hex(), p.rig.written())
        }

    // ── received messages ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aReceivedMessageIsStoredThenHandedOverThenAcknowledged() =
        runTest {
            for ((delivery, answer) in listOf(q1(7) to PacketType.PubAck, q2(7) to PacketType.PubRec)) {
                val p = process()
                p.rig.live()
                val packet = pub(delivery, "in")
                p.feed(packet)
                assertEquals(emptyList(), p.rig.inbound.ordered, "$answer: handed over before it is stored")
                assertEquals(listOf(pub(delivery, "in").hex()), p.engine.packets())
                p.storeAnswers()
                val (seq, text) =
                    p.rig.inbound.ordered
                        .single()
                assertEquals(pub(delivery, "in").hex(), text)
                assertEquals("", p.rig.written(), "$answer before the application is done")
                p.rig.settle(seq)
                p.pass()
                assertEquals("", p.rig.written(), "$answer before that is stored")
                p.settle()
                assertEquals(ack(answer, 7).hex(), p.rig.written())
            }
        }

    @Test
    fun pubCompWaitsUntilTheMessageIsOverInTheStore() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q2(7), "in"))
            p.settle()
            p.rig.settle(
                p.rig.inbound.ordered
                    .single()
                    .first,
            )
            p.settle()
            p.rig.written()
            p.feed(ack(PacketType.PubRel, 7))
            assertEquals("", p.rig.written(), "PUBCOMP, and the identifier names a new message the restarted session would drop")
            p.settle()
            assertEquals(ack(PacketType.PubComp, 7).hex(), p.rig.written())
            assertEquals(emptyList(), p.engine.packets())
        }

    @Test
    fun aRestartedSessionHandsOverWhatWasNotHandledAndAnswersTheRestFromTheStore() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q2(1), "handled"))
            first.feed(pub(q2(2), "not handled"))
            first.settle()
            first.rig.settle(
                first.rig.inbound.ordered[0]
                    .first,
            )
            first.settle()

            val second = process(disk)
            second.pass()
            assertEquals(
                listOf(pub(q2(2), "not handled").hex()),
                second.rig.inbound.ordered
                    .map { it.second },
                "handed over with no link",
            )
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q2(1).redelivered(), "handled"))
            second.feed(pub(q2(2).redelivered(), "not handled"))
            second.settle()
            assertEquals(ack(PacketType.PubRec, 1).hex(), second.rig.written(), "handled in the process before")
            second.rig.settle(
                second.rig.inbound.ordered
                    .single()
                    .first,
            )
            second.settle()
            assertEquals(ack(PacketType.PubRec, 2).hex(), second.rig.written())
            assertEquals(1, second.rig.inbound.ordered.size, "neither is handed over again")
        }

    @Test
    fun aMessageWhoseLinkEndsBeforeItIsStoredIsTheServersToSendAgain() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q2(7), "in"))
            p.rig.link.lose()
            p.settle()
            assertEquals(emptyList(), p.rig.inbound.ordered)
            assertEquals(emptyList(), p.engine.packets())
            p.rig.live(SessionPresent.Present)
            p.feed(pub(q2(7).redelivered(), "in"))
            p.settle()
            assertEquals(1, p.rig.inbound.ordered.size)
        }

    /** Its handler outlived the link: the entry is over when it is done, and the server's second copy is an entry of its own. */
    @Test
    fun aQos1HandlerThatOutlivesItsLinkEndsItsOwnEntry() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q1(7), "in"))
            p.settle()
            p.rig.link.lose()
            p.settle()
            p.rig.live(SessionPresent.Present)
            p.feed(pub(q1(7).redelivered(), "in"))
            p.settle()
            assertEquals(2, p.engine.packets().size)
            p.rig.settle(
                p.rig.inbound.ordered[0]
                    .first,
            )
            p.settle()
            assertEquals(1, p.engine.packets().size)
            assertEquals("", p.rig.written(), "the second copy is not handled yet")
            p.rig.settle(
                p.rig.inbound.ordered[1]
                    .first,
            )
            p.settle()
            assertEquals(ack(PacketType.PubAck, 7).hex(), p.rig.written())
            p.settle()
            assertEquals(emptyList(), p.engine.packets())
        }

    /** The server forgot the session: it names nothing of it any more. What the application still handles is over when it is done. */
    @Test
    fun aFreshSessionAtTheServerEndsEveryReceivedEntry() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(pub(q2(1), "handled"))
            p.feed(pub(q2(2), "in work"))
            p.settle()
            p.rig.settle(
                p.rig.inbound.ordered[0]
                    .first,
            )
            p.settle()
            p.rig.link.lose()
            p.pass()
            p.rig.live(SessionPresent.Absent)
            p.settle()
            assertEquals(listOf(pub(q2(2), "in work").hex()), p.engine.packets())
            p.rig.settle(
                p.rig.inbound.ordered[1]
                    .first,
            )
            p.settle()
            assertEquals(emptyList(), p.engine.packets())
        }

    @Test
    fun aStoppedStoreAcknowledgesNothingAndHandsNothingOver() =
        runTest {
            val p = process(memory = FailingMemory(left = 2))
            p.rig.live()
            p.feed(pub(q1(1), "stored"))
            p.settle()
            p.feed(pub(q1(2), "not stored"))
            p.feed(pub(q2(3), "not stored either"))
            p.feed(pub(Delivery.AtMostOnce, "q0"))
            repeat(3) { p.pass() }
            assertEquals(
                listOf(pub(q1(1), "stored").hex()),
                p.rig.inbound.ordered
                    .map { it.second },
            )
            assertEquals(1, p.rig.inbound.atMostOnce.size, "QoS 0 goes on")
            // Handled, but that cannot be stored: not acknowledged either, so the server sends it to the next session.
            p.rig.settle(
                p.rig.inbound.ordered
                    .single()
                    .first,
            )
            repeat(3) { p.pass() }
            assertEquals("", p.rig.written())
            assertEquals(1, p.told.size, "the observer is told once")
            assertTrue(!p.rig.link.isEnded, "the link stays")
        }

    /** Nothing of it is ever acknowledged, so the window never empties; that is no broken rule of the server's, and no overrun. */
    @Test
    fun aStoppedStoreDoesNotEndTheLinkHoweverMuchComes() =
        runTest {
            val p =
                Process.open(proto, memory = FailingMemory(left = 2), window = 1, limits = Limits.Default.withMaxHeldMessages(2))
            p.rig.live()
            p.feed(pub(q1(1), "stored"))
            p.settle()
            // Takes nothing any more, from this publish on.
            p.publish(QoS.AtLeastOnce)
            p.rig.settle(
                p.rig.inbound.ordered
                    .single()
                    .first,
            )
            p.pass()
            for (i in 2..9) p.feed(pub(q1(i), "m$i"))
            assertTrue(!p.rig.link.isEnded)
            assertEquals("", p.rig.written())
        }

    @Test
    fun aFullStoreHoldsReceivedMessagesInOrderUntilThereIsRoom() =
        runTest {
            val p = process(bounds = StoreBounds(entries = 2, bytes = Long.MAX_VALUE))
            p.rig.live()
            for (i in 1..3) p.feed(pub(q1(i), "m$i"))
            for (i in 1..3) {
                p.settle()
                assertEquals(
                    (1..i).map { pub(q1(it), "m$it").hex() },
                    p.rig.inbound.ordered
                        .map { it.second },
                )
                p.rig.settle(
                    p.rig.inbound.ordered
                        .last()
                        .first,
                )
                p.settle()
            }
            assertEquals((1..3).joinToString("") { ack(PacketType.PubAck, it).hex() }, p.rig.written())
            assertEquals(emptyList(), p.told, "a full store works on")
        }

    // ── over, and packet identifiers after a restart ────────────────────────────────────────────────────────────────

    @Test
    fun aMessageIsOverInTheStoreHoweverItEnds() =
        runTest {
            val p = process()
            p.rig.live()
            val one = p.publish(QoS.AtLeastOnce)
            val two = p.publish(QoS.ExactlyOnce)
            val back = p.publish(QoS.AtLeastOnce)
            assertTrue(back.claimForTakeBack(back.generation()))
            p.settle()
            p.feed(ack(PacketType.PubAck, one.packetId))
            p.feed(ack(PacketType.PubRec, two.packetId))
            p.settle()
            p.feed(ack(PacketType.PubComp, two.packetId))
            p.settle()
            assertEquals(MqttOutcome.NOT_SENT_TAKEN_BACK, back.rec.settled?.kind)
            assertEquals(emptyList(), p.engine.packets())
        }

    @Test
    fun aRestartedSessionKeepsEveryPacketIdentifierItsMessagesHave() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            val ops = (1..5).map { first.publish(QoS.ExactlyOnce, "m$it") }
            first.settle()
            for (i in listOf(0, 2)) {
                first.feed(ack(PacketType.PubRec, ops[i].packetId))
                first.settle()
                first.feed(ack(PacketType.PubComp, ops[i].packetId))
            }
            first.settle()
            val left = listOf(1, 3, 4)

            val second = process(disk)
            val new = (1..3).map { second.place(QoS.ExactlyOnce, "new$it") }
            assertTrue(new.none { n -> left.any { ops[it].packetId == n.packetId } }, "new ${new.map { it.packetId }}")
            second.rig.live(SessionPresent.Present)
            second.settle()
            assertEquals(
                left.joinToString("") { pub(q2(ops[it].packetId).redelivered(), "m${it + 1}").hex() } +
                    new.joinToString("") { pub(q2(it.packetId), "new${new.indexOf(it) + 1}").hex() },
                second.rig.written(),
                "in the order they were published",
            )
        }

    /** Nobody was told that they were lost, so they are not. */
    @Test
    fun aRestartedSessionSendsItsMessagesAsNewOnesWhenTheServerForgotIt() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            val a = first.publish(QoS.AtLeastOnce, "a")
            val b = first.publish(QoS.ExactlyOnce, "b")
            first.settle()

            val second = process(disk)
            second.rig.live(SessionPresent.Absent)
            second.settle()
            assertEquals(pub(q1(a.packetId), "a").hex() + pub(q2(b.packetId), "b").hex(), second.rig.written())
        }

    /** An identifier the server uses again for a new message ends the entry of the one before, though that was never said to be over. */
    @Test
    fun aNewMessageUnderAnAnsweredIdentifierIsNotTakenForTheOneBefore() =
        runTest {
            val disk = InMemoryRecords()
            val first = process(disk)
            first.rig.live()
            first.feed(pub(q1(7), "old"))
            first.settle()
            first.rig.settle(
                first.rig.inbound.ordered
                    .single()
                    .first,
            )
            first.pass()
            // It dies when "handled" is stored and PUBACK is out, before "over".
            val second = process(disk)
            second.rig.live(SessionPresent.Present)
            second.feed(pub(q1(7), "new"))
            second.settle()
            assertEquals(
                listOf(pub(q1(7), "new").hex()),
                second.rig.inbound.ordered
                    .map { it.second },
            )
            assertEquals(listOf(pub(q1(7), "new").hex()), second.engine.packets())
        }

    @Test
    fun theEngineMayBeToldThatAnUnknownEntryIsOver() =
        runTest {
            val p = process()
            p.rig.live()
            p.feed(ack(PacketType.PubRel, 9))
            p.settle()
            assertEquals(ack(PacketType.PubComp, 9).hex(), p.rig.written(), "after a crash behind \"over\", PUBREL comes again")
        }
}

class Ledger311Test : LedgerTests<Unit>(V311)

class Ledger5Test : LedgerTests<DisconnectReason>(V5)
