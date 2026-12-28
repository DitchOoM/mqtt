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

/** What the session tells the server of its own messages waits for the store, and a restarted session knows what it owes. The storage answers when the test says so. */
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
}

class Ledger311Test : LedgerTests<Unit>(V311)

class Ledger5Test : LedgerTests<DisconnectReason>(V5)
