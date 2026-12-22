@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.DisconnectOp
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.SessionWord
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.Session
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch

/** Our DISCONNECT. */
internal class ClientDisconnect(
    machines: MqttMachines<*>,
    session: SessionWord = SessionWord.Plan,
) : DisconnectOp(machines, session) {
    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

/** The number a session's observed facts name it by (`mqtt#3`), process-wide. */
internal object SessionNumbers {
    private val last = AtomicLong(1)

    fun next(): Where.Session = Where.Session("mqtt#${last.incrementAndFetch()}")
}

/** Drains an observer's lane on [Dispatchers.Default]: never inline in the offering call; what the observer throws reaches that thread's uncaught route. */
internal object ObserverDrains : DrainStart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("mqtt-observer"))

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }
}
