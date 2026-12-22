package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Settlement
import kotlin.test.Test
import kotlin.test.assertEquals

/** Two rules of the QoS 2 flow that only an unusual order shows. */
abstract class QosTwoRulesTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** "It MUST send PUBREL packets in the order in which the corresponding PUBREC packets were received" ([MQTT-4.6.0-4]). */
    @Test
    fun pubRelsLeaveInTheOrderOfThePubRecs() {
        val rig = Rig(proto, limits = Limits.Default)
        rig.live()
        val ids = List(3) { rig.publish(QoS.ExactlyOnce).second.value }
        rig.written()
        val order = listOf(ids[2], ids[0], ids[1])
        rig.link.feed(bytes { out -> for (id in order) out.write(proto.ack(PacketType.PubRec, id, 0)) })
        assertEquals(order.joinToString("") { proto.ack(PacketType.PubRel, it, 0).hex() }, rig.written())
    }
}

class QosTwoRules311Test : QosTwoRulesTests<Unit>(V311)

class QosTwoRules5Test : QosTwoRulesTests<DisconnectReason>(V5) {
    /**
     * "If it has sent a PUBREC with a Reason Code of 0x80 or greater, the receiver MUST treat any subsequent PUBLISH packet that contains
     * that Packet Identifier as being a new Application Message" ([MQTT-4.3.3-9]), also one sent again on a later link (DUP).
     */
    @Test
    fun afterAFailedPubRecTheIdentifierNamesANewMessage() {
        val rig = Rig(V5)
        rig.live()
        val first = Delivery.exactlyOnce(PacketId.of(7))
        rig.link.feed(V5.publish(first, "t/a", "fails"))
        rig.settle(
            rig.inbound.ordered
                .single()
                .first,
            Settlement.Abandoned,
        )
        assertEquals(V5.ack(PacketType.PubRec, 7, 0x80).hex(), rig.written())
        rig.link.feed(V5.publish(first.redelivered(), "t/a", "new"))
        assertEquals(2, rig.inbound.ordered.size)
    }
}
