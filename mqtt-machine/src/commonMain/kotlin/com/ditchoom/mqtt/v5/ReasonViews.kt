package com.ditchoom.mqtt.v5

import com.ditchoom.mqtt.client.AckReason
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.RequestResult
import com.ditchoom.mqtt.client.SubscribeResult

// The shared client's outcomes carry a neutral WireCode, so a 3.1.1 app does not carry 5.0's reason-code tables. These are
// the typed 5.0 views over them: a lookup in the per-packet table the byte belongs to, free of allocation (the tables hold
// one shared instance per byte). They are meant for what a 5.0 client reported; on a 3.1.1 client they read the same byte.

/** The PUBACK/PUBREC code of this answer: `Success` or `NoMatchingSubscribers` (0x10). */
public val AckReason.Given.reason5: PubAckReason get() = PubAckReason.of(code.wire.toInt())

/** The PUBACK/PUBREC failure code the server refused the publish with. */
public val PublishResult.Refused.reason5: PubAckReason get() = PubAckReason.of(code.wire.toInt())

/** The SUBACK failure code the server refused the filter with. */
public val SubscribeResult.Refused.reason5: SubAckReason get() = SubAckReason.of(code.wire.toInt())

/** The DISCONNECT code (§4.13) that describes this violation: what the client sent on 5.0. */
public val MqttViolation.reason5: DisconnectReason get() = DisconnectReason.of(code.wire.toInt())

/** The PUBACK/PUBREC failure code the broker refused the question with. */
public val RequestResult.Refused.reason5: PubAckReason get() = PubAckReason.of(code.wire.toInt())
