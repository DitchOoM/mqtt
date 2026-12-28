package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.client.ConnectRefused
import com.ditchoom.mqtt.client.MalformedPacket
import com.ditchoom.mqtt.client.ReceiveMaximumExceeded
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The packet flows of the 3.0.0 client (ControlPacketProcessor, OutboundWindow, SendQuotaTest), now the machine's, run
 * for 3.1.1 and 5.0 over the test kit's harness and the session core. Every expected byte is the codecs' own encoding.
 */
abstract class MachineFlowTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun pub(
        delivery: Delivery,
        payload: String = "p",
    ) = proto.publish(delivery, "t/a", payload)

    private fun ack(
        type: PacketType,
        id: Int,
        reason: Int = 0,
    ) = proto.ack(type, id, reason)

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    private fun q2(id: Int) = Delivery.exactlyOnce(PacketId.of(id))

    private fun Rig<C>.verdict(): Failure = machines.verdict(End.WeReset(EndCode.None))

    // ── connect ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun connectIsWrittenFirstAndAQos1PublishWaitsOfflineForConnAck() {
        val r = Rig(proto)
        r.open()
        val (op, id) = r.publish(QoS.AtLeastOnce)
        assertEquals("", r.written(), "nothing but CONNECT before CONNACK")
        r.link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        assertEquals(pub(q1(id.value)).hex(), r.written())
        assertEquals(null, op.rec.settled)
    }

    @Test
    fun theConnAckWaitIsBounded() {
        val r = Rig(proto)
        r.open()
        r.link.advance(15.seconds.inWholeNanoseconds)
        assertTrue(r.link.isEnded)
        assertEquals(LossKind.HandshakeUnanswered, assertIs<End.Lost>(r.verdict()).why)
    }

    @Test
    fun aRefusedConnAckEndsTheLinkRefusedWithItsTypedCode() {
        val r = Rig(proto)
        r.open()
        r.link.feed(proto.refusedConnAck())
        assertTrue(r.link.isEnded)
        assertIs<ConnectRefused>(r.verdict())
    }

    // ── outbound ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theIdentifierIsKnownAtReserveBeforeAnythingIsSent() {
        val r = Rig(proto)
        r.live()
        val op = RecPublish(r.machines, proto.publishBody("t/a", "p", QoS.AtLeastOnce), QoS.AtLeastOnce)
        r.session.reserve(op, { fail("full") }, { fail("ended") }) { seq ->
            val id = op.placed(r.session, seq)
            r.link.flush()
            assertEquals("", r.written(), "reserved, not submitted: nothing is sent (the caller persists now)")
            r.session.submit(seq)
            r.link.flush()
            assertEquals(pub(q1(id.value)).hex(), r.written())
        }
    }

    @Test
    fun qos0SettlesWritten() {
        val r = Rig(proto)
        r.live()
        val (op, _) = r.publish(QoS.AtMostOnce)
        assertEquals(pub(Delivery.AtMostOnce).hex(), r.written())
        assertEquals(MqttOutcome.WRITTEN, op.rec.settled?.kind)
    }

    @Test
    fun qos1ReachesWrittenAtItsFirstWriteAndSettlesAtPubAck() {
        val r = Rig(proto)
        r.live()
        val (op, id) = r.publish(QoS.AtLeastOnce)
        assertEquals(pub(q1(id.value)).hex(), r.written())
        assertEquals(listOf(MqttOutcome.WRITTEN), op.rec.milestones.map { it.kind })
        r.link.feed(ack(PacketType.PubAck, id.value))
        assertEquals(MqttOutcome.ACKED, op.rec.settled?.kind)
    }

    @Test
    fun qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp() {
        val r = Rig(proto)
        r.live()
        val (op, id) = r.publish(QoS.ExactlyOnce)
        assertEquals(pub(q2(id.value)).hex(), r.written())
        r.link.feed(ack(PacketType.PubRec, id.value))
        assertEquals(listOf(MqttOutcome.WRITTEN, MqttOutcome.RECEIVED), op.rec.milestones.map { it.kind })
        assertEquals(ack(PacketType.PubRel, id.value).hex(), r.written())
        assertEquals(null, op.rec.settled)
        r.link.feed(ack(PacketType.PubComp, id.value))
        assertEquals(MqttOutcome.COMPLETED, op.rec.settled?.kind)
    }

    @Test
    fun subscribeSettlesWithTheSubAckCodes() {
        val r = Rig(proto)
        r.live()
        val op = RecList(r.machines, proto.subscribeBody("t/#", QoS.AtLeastOnce))
        val id = r.submit(op)
        assertEquals(bytesOf { op.body.write(it, id.value) }, r.written())
        r.link.feed(proto.subAck(id.value, QoS.AtLeastOnce))
        assertEquals(MqttOutcome.ANSWERED, op.rec.settled?.kind)
        assertEquals(listOf(1), op.codes.toList())
    }

    @Test
    fun ourDisconnectIsWrittenThenFinishesTheStream() {
        val r = Rig(proto)
        r.live()
        val op = RecDisconnect(r.machines)
        r.submit(op)
        assertEquals(proto.disconnect(r.wire.normal).hex(), r.link.writtenHex().substringBefore("|"))
        assertEquals(MqttOutcome.WRITTEN, op.rec.settled?.kind)
        assertIs<End.WeFinished>(r.verdict())
        // Later turns before the link ends write nothing and do not ask the outlet for room (the kit fails the test if so).
        r.link.flush()
        assertEquals("", r.link.writtenHex())
    }

    // ── a link ends and the session resumes, or does not ────────────────────────────────────────────────────────────

    @Test
    fun publishesTheServerDidNotResumeFailSessionDiscarded() {
        val r = Rig(proto)
        r.live()
        val (op, _) = r.publish(QoS.AtLeastOnce)
        r.written()
        r.link.lose()
        assertEquals(null, op.rec.settled)
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        assertEquals(MqttOutcome.SESSION_DISCARDED, op.rec.settled?.kind)
        assertEquals("", r.written())
    }

    @Test
    fun aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels() {
        val r = Rig(proto)
        r.live()
        val (first, id1) = r.publish(QoS.AtLeastOnce)
        val (second, id2) = r.publish(QoS.ExactlyOnce)
        r.written()
        r.link.feed(ack(PacketType.PubRec, id2.value))
        r.written()
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        assertEquals(pub(q1(id1.value).redelivered()).hex() + ack(PacketType.PubRel, id2.value).hex(), r.written())
        r.link.feed(ack(PacketType.PubAck, id1.value))
        r.link.feed(ack(PacketType.PubComp, id2.value))
        assertEquals(MqttOutcome.ACKED, first.rec.settled?.kind)
        assertEquals(MqttOutcome.COMPLETED, second.rec.settled?.kind)
    }

    // ── inbound ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun qos0IsHandedUpAndNeverAcknowledged() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(Delivery.AtMostOnce))
        assertEquals(listOf(pub(Delivery.AtMostOnce).hex()), r.inbound.atMostOnce)
        r.link.flush()
        assertEquals("", r.written())
    }

    @Test
    fun aQos1AckLeavesOnlyAfterItsHandlerSettles() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(q1(7)))
        assertEquals(listOf(pub(q1(7)).hex()), r.inbound.ordered.map { it.second })
        assertEquals("", r.written())
        r.settle(r.inbound.ordered[0].first)
        assertEquals(ack(PacketType.PubAck, 7).hex(), r.written())
    }

    @Test
    fun acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcksWithNoDefaultTimeout() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(q1(7), "1"))
        r.link.advance(5.seconds.inWholeNanoseconds)
        r.link.feed(pub(q1(8), "2"))
        assertEquals(2, r.inbound.ordered.size, "the later message is still delivered")
        r.settle(r.inbound.ordered[1].first)
        assertEquals("", r.written(), "8 is handled but waits behind 7")
        r.link.advance(1.hours.inWholeNanoseconds)
        r.link.flush()
        assertEquals("", r.written(), "no default timeout")
        assertTrue(!r.link.isEnded)
        r.machines.places.lag({ fail("lag shows the stuck handler") }) { unretired, since ->
            assertEquals(2, unretired)
            assertEquals(0L, since.raw, "the oldest unfinished waits since it arrived")
        }
        r.settle(r.inbound.ordered[0].first)
        assertEquals(ack(PacketType.PubAck, 7).hex() + ack(PacketType.PubAck, 8).hex(), r.written())
        r.machines.places.lag({ }) { n, _ -> fail("$n still unretired") }
    }

    @Test
    fun anAbandonedHandlerIsAcknowledgedWithAFailureAndNotRedelivered() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(q1(7)))
        r.settle(r.inbound.ordered[0].first, Settlement.Abandoned)
        assertEquals(ack(PacketType.PubAck, 7, 0x80).hex(), r.written())
    }

    @Test
    fun qos2IsAcknowledgedWithPubRecAfterItsHandlerAndPubRelGetsPubComp() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(q2(9)))
        assertEquals("", r.written())
        r.settle(r.inbound.ordered[0].first)
        assertEquals(ack(PacketType.PubRec, 9).hex(), r.written())
        r.link.feed(ack(PacketType.PubRel, 9))
        assertEquals(ack(PacketType.PubComp, 9).hex(), r.written())
    }

    @Test
    fun ourOwnAcksAreStillReadWhileTheInboundWindowIsFull() {
        val r = Rig(proto, window = 1)
        r.live()
        val (op, id) = r.publish(QoS.AtLeastOnce)
        r.written()
        r.link.feed(pub(q1(3)))
        r.link.feed(ack(PacketType.PubAck, id.value))
        assertEquals(MqttOutcome.ACKED, op.rec.settled?.kind, "a handler awaiting its own publish's ack does not deadlock")
    }

    // ── DUP: handled before the link died ─────────────────────────────────────────────────────────────────────────

    @Test
    fun aPersistentSessionAcknowledgesARedeliveryOfAHandledMessageWithoutRunningItAgain() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q1(5)))
        r.machines.places.settle(r.inbound.ordered[0].first, Settlement.Done)
        r.link.lose() // handled, not yet acknowledged
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q1(5).redelivered()))
        assertEquals(1, r.inbound.ordered.size, "the handler does not run again")
        assertEquals(ack(PacketType.PubAck, 5).hex(), r.written())
    }

    @Test
    fun aCleanSessionDeliversARedeliveryAgainAtLeastOnce() {
        val r = Rig(proto, start = SessionStart.Clean)
        r.live()
        r.link.feed(pub(q1(5)))
        r.machines.places.settle(r.inbound.ordered[0].first, Settlement.Done)
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        r.link.feed(pub(q1(5).redelivered()))
        assertEquals(2, r.inbound.ordered.size, "at-least-once: the handler runs again")
    }

    @Test
    fun aLinkThatDiesMidHandlerRedeliversAndTheLateSettleIsSuperseded() {
        val r = Rig(proto)
        r.live()
        r.link.feed(pub(q1(5)))
        val first = r.inbound.ordered[0].first
        r.link.lose()
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q1(5).redelivered()))
        assertEquals(2, r.inbound.ordered.size)
        assertEquals(Settle.Superseded, r.machines.places.settle(first, Settlement.Done))
        r.settle(r.inbound.ordered[1].first)
        assertEquals(ack(PacketType.PubAck, 5).hex(), r.written())
    }

    // ── keep alive ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun keepAlivePingsWhenIdleAndAMissingPingRespEndsTheLinkAtItsDeadline() {
        val r = Rig(proto, keepAlive = 10)
        r.live()
        r.link.advance(10.seconds.inWholeNanoseconds)
        assertEquals(proto.pingReq().hex(), r.written())
        r.link.feed(proto.pingResp())
        r.link.advance(10.seconds.inWholeNanoseconds)
        assertEquals(proto.pingReq().hex(), r.written())
        r.link.advance(10.seconds.inWholeNanoseconds)
        assertTrue(r.link.isEnded)
        assertEquals(LossKind.KeepAliveUnanswered, assertIs<End.Lost>(r.verdict()).why)
    }

    // ── ends ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aStreamFinishedMidPacketIsTruncatedWithCountsOnly() {
        val r = Rig(proto)
        r.live()
        val whole = pub(q1(4))
        whole.setLimit(whole.position() + 3)
        r.link.feed(whole, Mark.Finished)
        r.link.lose()
        val end = assertIs<End.Truncated>(r.verdict())
        assertEquals(3L, end.receivedBytes)
        assertTrue(end.expectedBytes > 3)
    }

    @Test
    fun aFinishedStreamEndsTheLinkByItself() {
        // The peer's FIN is no reason to wait: a link that only we can still write to serves nobody. The machine ends it, as a lost link.
        val r = Rig(proto)
        r.live()
        r.link.finish()
        assertTrue(r.link.isEnded, "the link ended with the peer's finish; nobody had to end it")
        assertIs<End.Lost>(r.machines.verdict(End.PeerFinished))
    }

    @Test
    fun aFinishedStreamBeforeConnAckEndsTheLinkByItself() {
        val r = Rig(proto)
        r.open()
        r.link.finish()
        assertTrue(r.link.isEnded)
        assertIs<End.Lost>(r.machines.verdict(End.PeerFinished))
    }

    @Test
    fun aCloseWithoutDisconnectIsALostLink() {
        val r = Rig(proto)
        r.live()
        r.link.finish()
        r.link.end(End.PeerFinished)
        assertIs<End.Lost>(r.machines.verdict(End.PeerFinished))
    }
}

internal fun bytesOf(write: (com.ditchoom.buffer.WriteBuffer) -> Unit): String = bytes(write).hex()

class Mqtt311MachineTest : MachineFlowTests<Unit>(V311) {
    @Test
    fun pastTheWindowMessagesWaitInTheStoreInArrivalOrder() {
        val r = Rig(V311, window = 1)
        r.live()
        r.link.feed(V311.publish(Delivery.atLeastOnce(PacketId.of(1)), "t/a", "1"))
        r.link.feed(V311.publish(Delivery.atLeastOnce(PacketId.of(2)), "t/a", "2"))
        assertEquals(1, r.inbound.ordered.size, "the second waits for a place")
        r.settle(r.inbound.ordered[0].first)
        assertEquals(2, r.inbound.ordered.size, "and gets the place the first left")
        assertEquals(V311.ack(PacketType.PubAck, 1, 0).hex(), r.written())
    }

    @Test
    fun pastTheStoreBoundTheSessionEndsOverrunAndTheBrokerRedelivers() {
        val one = V311.publish(Delivery.atLeastOnce(PacketId.of(1)), "t/a", "1").remaining().bytes
        val r = Rig(V311, window = 1, limits = Limits.Default.withMaxHeldBytes(one))
        r.live()
        r.link.feed(V311.publish(Delivery.atLeastOnce(PacketId.of(1)), "t/a", "1"))
        r.link.feed(V311.publish(Delivery.atLeastOnce(PacketId.of(2)), "t/a", "2"))
        assertTrue(!r.link.isEnded)
        r.link.feed(V311.publish(Delivery.atLeastOnce(PacketId.of(3)), "t/a", "3"))
        assertTrue(r.link.isEnded)
        val end = assertIs<End.Overrun>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(Limit.HeldBytes, end.which)
    }
}

class Mqtt5MachineTest : MachineFlowTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5) {
    @Test
    fun theServersReceiveMaximumBoundsOurUnackedPublishes() {
        val r = Rig(V5)
        r.live(receiveMaximum = 2)
        val (a, ida) = r.publish(QoS.AtLeastOnce)
        val (_, idb) = r.publish(QoS.ExactlyOnce)
        val (_, idc) = r.publish(QoS.AtLeastOnce)
        assertEquals(
            V5.publish(Delivery.atLeastOnce(ida), "t/a", "p").hex() + V5.publish(Delivery.exactlyOnce(idb), "t/a", "p").hex(),
            r.written(),
            "the third waits for quota",
        )
        r.link.feed(V5.ack(PacketType.PubAck, ida.value, 0))
        assertEquals(MqttOutcome.ACKED, a.rec.settled?.kind)
        assertEquals(V5.publish(Delivery.atLeastOnce(idc), "t/a", "p").hex(), r.written())
    }

    @Test
    fun aFailureReasonOnPubAckSettlesRefused() {
        val r = Rig(V5)
        r.live()
        val (op, id) = r.publish(QoS.AtLeastOnce)
        r.written()
        r.link.feed(V5.ack(PacketType.PubAck, id.value, 0x87))
        assertEquals(MqttOutcome.of(MqttOutcome.REFUSED, 0x87), op.rec.settled)
    }

    @Test
    fun aServerPastOurReceiveMaximumBreaksTheProtocol() {
        val r = Rig(V5, window = 1)
        r.live()
        r.link.feed(V5.publish(Delivery.atLeastOnce(PacketId.of(1)), "t/a", "1"))
        r.link.feed(V5.publish(Delivery.atLeastOnce(PacketId.of(2)), "t/a", "2"))
        assertEquals(V5.disconnect(com.ditchoom.mqtt.v5.ReasonCode.ReceiveMaximumExceeded).hex(), r.written())
        assertTrue(r.link.hasRefused)
        val end = assertIs<ReceiveMaximumExceeded>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(com.ditchoom.mqtt.v5.ReasonCode.ReceiveMaximumExceeded.wire, end.code.wire)
        r.inbound.ordered.forEach { r.machines.places.settle(it.first, Settlement.Done) }
    }

    @Test
    fun aServerDisconnectEndsThePeerFinishedWithItsReason() {
        val r = Rig(V5)
        r.live()
        r.link.feed(V5.disconnect(com.ditchoom.mqtt.v5.ReasonCode.ServerShuttingDown))
        val end = assertIs<End.PeerClosed>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(com.ditchoom.mqtt.v5.ReasonCode.ServerShuttingDown, end.code)
    }

    @Test
    fun aMalformedPacketIsDisconnectedWithItsReason() {
        val r = Rig(V5)
        r.live()
        r.link.feed(
            bytes {
                it.writeByte(0)
                it.writeByte(0)
            },
        )
        assertEquals(V5.disconnect(com.ditchoom.mqtt.v5.ReasonCode.MalformedPacket).hex(), r.written())
        val end = assertIs<MalformedPacket>(r.machines.verdict(End.WeReset(EndCode.None)))
        assertEquals(com.ditchoom.mqtt.v5.ReasonCode.MalformedPacket.wire, end.code.wire)
    }
}
