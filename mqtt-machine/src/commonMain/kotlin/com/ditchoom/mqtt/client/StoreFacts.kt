@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where

/**
 * The session's store stopped, for good, because of [why]. Told once. From now on every QoS 1/2 publish that is not stored yet is
 * answered with it and not sent; QoS 0, which is never stored, goes on. Nothing is kept in memory instead.
 */
@MqttEngineApi
public class MqttStoreStopped internal constructor(
    public val why: StoreFailure.AtWork,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
}

/** The store does not do its part: it did not take a publish, or it stopped before it could let go of one. */
internal class StoreUnavailable(
    val why: Append.Refused,
) : MqttUnavailable {
    override fun toString(): String = "Failure/Unavailable/Mqtt/StoreUnavailable($why)"
}
