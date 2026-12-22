@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §3.2.2.3.7: a client that gave no identifier is named by the server, and every later CONNECT asks for that name. */
class AssignedClientIdTests {
    private fun connectBytes(wire: Wire5): String {
        val written = bytes { wire.writeConnect(it, wire.firstStart) }
        val hex = written.hex()
        assertEquals(wire.connectSize(wire.firstStart), hex.length / 2, "the size announced is the size written")
        return hex
    }

    private fun connAckNaming(id: TextProperty) =
        bytes {
            Mqtt5ConnAck(
                SessionPresent.Absent,
                ReasonCode.Success,
                ConnAckProperties.None.withAssignedClientIdentifier(id),
            ).encodeInto(it)
        }

    private fun hexOf(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test
    fun theNextConnectCarriesTheIdentifierTheServerAssigned() {
        val wire = Wire5(Mqtt5Connect(""))
        val first = connectBytes(wire)
        assertFalse(first.contains(hexOf("srv-7")))
        val ack = connAckNaming(TextProperty.Present("srv-7"))
        wire.peek(ack, Int.MAX_VALUE)
        wire.connAck(ack)
        val second = connectBytes(wire)
        assertTrue(second.contains(hexOf("srv-7")), "CONNECT $second names the session the server assigned")
        assertEquals(first.length + 2 * "srv-7".length, second.length)
    }

    @Test
    fun aClientThatNamedItselfKeepsItsName() {
        val wire = Wire5(Mqtt5Connect("mine"))
        val ack = connAckNaming(TextProperty.Present("srv-7"))
        wire.peek(ack, Int.MAX_VALUE)
        wire.connAck(ack)
        val after = connectBytes(wire)
        assertTrue(after.contains(hexOf("mine")))
        assertFalse(after.contains(hexOf("srv-7")))
    }
}
