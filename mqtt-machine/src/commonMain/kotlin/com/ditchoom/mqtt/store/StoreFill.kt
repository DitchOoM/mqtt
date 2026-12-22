package com.ditchoom.mqtt.store

import com.ditchoom.mqtt.connection.MqttEngineApi

/** How full a client's store is. */
sealed interface StoreFill {
    /** The client keeps nothing beyond itself. */
    data object NoStore : StoreFill

    /**
     * It holds [entries] messages, sent and received, [bytes] together, of what [bounds] allows. All sessions in the store count, also those
     * of other client ids. Subscriptions do not count: a full store takes them. Each number is as it was when read.
     */
    class Of
        @MqttEngineApi
        constructor(
            val entries: Long,
            val bytes: Long,
            val bounds: StoreBounds,
        ) : StoreFill {
            override fun toString(): String =
                "StoreFill($entries of ${StoreBounds.text(bounds.entries)} entries, $bytes of ${StoreBounds.text(bounds.bytes)} B)"
        }
}

/**
 * How much of either of its bounds a store may hold before the observer is warned ([com.ditchoom.mqtt.client.MqttStoreNearlyFull]). It is
 * warned once, and again only after the store fell below two thirds of that.
 */
enum class WarnAt(
    val percent: Int,
) {
    Half(50),
    ThreeQuarters(75),
    NineTenths(90),
    ;

    /** From how many of [bound] on it is a warning: 1 at least, and [bound] itself is reached no earlier. */
    internal fun of(bound: Long): Long = (bound / 100 * percent + (bound % 100 * percent + 99) / 100).coerceAtLeast(1)
}
