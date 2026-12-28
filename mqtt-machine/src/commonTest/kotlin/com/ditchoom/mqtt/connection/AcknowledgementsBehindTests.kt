package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The server reads nothing for a while and goes on sending, without a store: the acknowledgements wait for room, and none is lost however
 * many messages are handled meanwhile. A window of two.
 */
abstract class AcknowledgementsBehindTests<C : Any> internal constructor(
    internal val proto: Proto<C>,
) {
    internal fun q1(id: Int) = proto.publish(Delivery.atLeastOnce(PacketId.of(id)), "t/a", "m$id")

    internal fun acks(ids: IntRange) = ids.joinToString("") { proto.ack(PacketType.PubAck, it, 0).hex() }

    /** Two windows arrived and were handled, and no acknowledgement had room. */
    internal fun blocked(): Rig<C> {
        val rig = Rig(proto, window = 2)
        rig.live()
        rig.link.room(0)
        for (id in 1..4) {
            rig.link.feed(q1(id))
            rig.settle(
                rig.inbound.ordered
                    .last()
                    .first,
            )
        }
        assertEquals("", rig.written())
        return rig
    }

    @Test
    fun everyAcknowledgementLeavesOnceAndInOrderWhenThereIsRoomAgain() {
        val rig = blocked()
        rig.link.room(1 shl 16)
        assertEquals(acks(1..4), rig.written())
        rig.link.feed(q1(5))
        rig.settle(
            rig.inbound.ordered
                .last()
                .first,
        )
        assertEquals(acks(5..5), rig.written(), "the window is free again")
    }
}

class AcknowledgementsBehind311Test : AcknowledgementsBehindTests<Unit>(V311) {
    /** 3.1.1 has no Receive Maximum: what comes beyond the window is held, and handed over once the acknowledgements left. */
    @Test
    fun whatComesMeanwhileIsHeldAndAcknowledgedToo() {
        val rig = blocked()
        for (id in 5..7) rig.link.feed(q1(id))
        assertEquals(4, rig.inbound.ordered.size, "two are acknowledged on paper, two hold the window")
        rig.link.room(1 shl 16)
        for (at in 4..6) {
            // The third of them is admitted once one of the two before it left the window.
            rig.settle(rig.inbound.ordered[at].first)
        }
        assertEquals(acks(1..7), rig.written())
    }
}

class AcknowledgementsBehind5Test : AcknowledgementsBehindTests<DisconnectReason>(V5) {
    /** A server that sends more than Receive Maximum while nothing of ours leaves is told so ([MQTT-3.3.4-9]); it is not taken on silently. */
    @Test
    fun aServerOverItsReceiveMaximumIsNotServedOn() {
        val rig = blocked()
        rig.link.feed(q1(5))
        assertEquals(4, rig.inbound.ordered.size)
        rig.link.room(1 shl 16)
        assertEquals(proto.disconnect(ReasonCode.ReceiveMaximumExceeded).hex(), rig.written())
    }
}
