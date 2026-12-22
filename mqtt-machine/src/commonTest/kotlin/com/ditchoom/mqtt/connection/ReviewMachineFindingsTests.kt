package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import kotlin.test.Test
import kotlin.test.assertEquals

/** The machine-level findings of the review of c8a0f5b (mqtt-review-c8a0f5b-2026-12-21.md), each red before its fix. */
abstract class ReviewMachineFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun pub(delivery: Delivery) = proto.publish(delivery, "t/a", "p")

    private fun ack(
        type: PacketType,
        id: Int,
    ) = proto.ack(type, id, 0)

    private fun q1(id: Int) = Delivery.atLeastOnce(PacketId.of(id))

    // ── 2: an acknowledged QoS 1 id is free again; a new message under it is not a redelivery ────────────────────────

    @Test
    fun aQos1PacketIdReusedByTheBrokerAfterItsPubAckRunsTheHandler() {
        val r = Rig(proto, start = SessionStart.Resume)
        r.live()
        r.link.feed(pub(q1(5)))
        r.settle(r.inbound.ordered[0].first)
        assertEquals(ack(PacketType.PubAck, 5).hex(), r.written(), "message X is acknowledged")
        r.link.lose() // the broker's next message under id 5 never reached us
        r.open()
        r.link.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
        r.link.feed(pub(q1(5).redelivered())) // the broker resends Y, a different message, under the freed id
        assertEquals(2, r.inbound.ordered.size, "Y reaches the handler")
    }
}

class Mqtt311ReviewMachineFindingsTest : ReviewMachineFindingsTests<Unit>(V311)

class Mqtt5ReviewMachineFindingsTest : ReviewMachineFindingsTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
