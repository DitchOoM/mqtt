package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Transport

/**
 * [to], where one dial of the session goes on over further links while its machine replaces the one that just ended: 3.1.1 wipes a
 * stale session with a clean link before the one that is kept. To the session (its state, its reconnect plan and budget) that is one
 * connect. [open] says whether the client still wants a link: once close was asked, the connect ends where it is.
 */
internal class OneConnect(
    private val to: Transport,
    private val machines: MqttMachines<*>,
    private val open: () -> Boolean,
) : Transport by to {
    override suspend fun run(session: Driven): Failure {
        while (true) {
            val before = machines.links
            val end = to.run(session.attempt())
            if (machines.links == before) machines.notReached(end)
            if (machines.link == MqttMachines.Link.Final || !open()) return end
        }
    }
}
