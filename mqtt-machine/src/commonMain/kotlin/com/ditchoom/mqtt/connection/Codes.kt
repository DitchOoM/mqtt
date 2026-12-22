package com.ditchoom.mqtt.connection

import com.ditchoom.outcome.WireCode

/**
 * A reason byte both protocol versions can name without 5.0's vocabulary: the codes of a protocol violation (the ones §4.13
 * gives a 5.0 DISCONNECT, which 3.1.1 describes the same breaches by), and [Success], the answer of a PUBLISH on 3.1.1,
 * whose PUBACK carries no code. A 5.0 caller reads these as 5.0's typed `ReasonCode` through the `reason5` views of
 * `com.ditchoom.mqtt.v5`; nothing here names a 5.0 type, so a 3.1.1-only app does not carry 5.0's reason-code tables.
 */
internal sealed class MqttCode(
    final override val wire: Long,
    final override val name: String,
) : WireCode {
    object Success : MqttCode(0x00, "Success")

    object MalformedPacket : MqttCode(0x81, "MalformedPacket")

    object ProtocolError : MqttCode(0x82, "ProtocolError")

    object ReceiveMaximumExceeded : MqttCode(0x93, "ReceiveMaximumExceeded")

    object TopicAliasInvalid : MqttCode(0x94, "TopicAliasInvalid")

    object PacketTooLarge : MqttCode(0x95, "PacketTooLarge")

    /** A byte the version defines no name for where it arrived (3.1.1's PUBACK carries none, so it is never built there). */
    class Unnamed(
        raw: Int,
    ) : MqttCode(raw.toLong(), "0x" + raw.toString(16).padStart(2, '0'))

    override fun toString(): String = name
}

/**
 * What a protocol version calls the reason bytes of the shared calls: the one place the shared client core reaches a
 * version's code vocabulary, so a 3.1.1 app never touches 5.0's tables (and a 5.0 app never touches 3.1.1's).
 */
internal interface Reasons {
    /** The success codes a PUBLISH's answer shares one [com.ditchoom.mqtt.client.AckReason] each for: [MqttCode.Success] first. */
    val successes: Array<WireCode>

    /** What a PUBACK or PUBREC with [code] tells the caller: nothing on 3.1.1 (its packets carry no code), the code itself on 5.0. */
    fun ackReason(code: WireCode): com.ditchoom.mqtt.client.AckReason

    /** The code for a success-range byte that is not one of [successes]. */
    fun answered(raw: Int): WireCode

    /** What the server refused a PUBLISH with: [raw], 0x80 or above (5.0; 3.1.1 never sees one). */
    fun publishRefusal(raw: Int): WireCode

    /** What the server refused a subscribed filter with: [raw], 0x80 or above. */
    fun subscribeRefusal(raw: Int): WireCode
}
