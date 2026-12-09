@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v5

import com.ditchoom.mqtt.core.MqttCodecInternals
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import kotlin.jvm.JvmInline

/** No Local (§3.8.3.1): whether our own publishes come back on this subscription. */
enum class LocalDelivery { Deliver, NoLocal }

/** Retain As Published (§3.8.3.1): whether forwarded messages keep their RETAIN flag. */
enum class RetainAsPublished { Cleared, Kept }

/** Retain Handling (§3.8.3.1): when retained messages are sent for a new subscription. */
enum class RetainHandling { SendOnSubscribe, SendIfNewSubscription, DoNotSend }

/** The options byte of one subscription. One `Int`; reserved bits cannot be set. */
@JvmInline
value class SubscriptionOptions private constructor(
    val raw: Int,
) {
    val maximumQoS: QoS get() = QoS.ofLevel(raw and 0b11)
    val localDelivery: LocalDelivery get() = if (raw and 0b100 != 0) LocalDelivery.NoLocal else LocalDelivery.Deliver
    val retainAsPublished: RetainAsPublished get() = if (raw and 0b1000 != 0) RetainAsPublished.Kept else RetainAsPublished.Cleared
    val retainHandling: RetainHandling get() = RetainHandling.entries[(raw ushr 4) and 0b11]

    fun withMaximumQoS(v: QoS) = SubscriptionOptions((raw and 0b11.inv()) or v.level)

    fun withLocalDelivery(v: LocalDelivery) = SubscriptionOptions((raw and 0b100.inv()) or (if (v == LocalDelivery.NoLocal) 0b100 else 0))

    fun withRetainAsPublished(v: RetainAsPublished) =
        SubscriptionOptions((raw and 0b1000.inv()) or (if (v == RetainAsPublished.Kept) 0b1000 else 0))

    fun withRetainHandling(v: RetainHandling) = SubscriptionOptions((raw and 0b11_0000.inv()) or (v.ordinal shl 4))

    override fun toString(): String = "SubscriptionOptions($maximumQoS, $localDelivery, $retainAsPublished, $retainHandling)"

    companion object {
        /** [qos], local delivery, RETAIN cleared, retained messages sent on subscribe: the spec's zero bits. */
        fun of(qos: QoS): SubscriptionOptions = SubscriptionOptions(qos.level)

        @MqttCodecInternals
        fun wire(raw: Int): SubscriptionOptions = SubscriptionOptions(raw)
    }
}

/** One topic filter of a 5.0 SUBSCRIBE and its options. */
class Mqtt5Subscription(
    val filter: TopicFilter,
    val options: SubscriptionOptions,
) {
    override fun toString(): String = "Mqtt5Subscription($filter, $options)"
}
