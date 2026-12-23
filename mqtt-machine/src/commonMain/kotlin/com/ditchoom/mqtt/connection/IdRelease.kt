@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.mqtt.PacketType

/**
 * PUBREL for each of the identifiers `1..slots`, and the PUBCOMP the server answers each with ([MQTT-4.3.3-3]: PUBCOMP whether the server
 * holds the identifier or not). One link's: a client that took over a session it holds nothing of must not use an identifier the server
 * may still hold from a QoS 2 message of the lost half, where a PUBLISH is taken for a repetition until PUBREL ([MQTT-4.3.3-2]). All are
 * written at once, so it costs one round trip however many messages wait. Lane only.
 */
internal class IdRelease(
    private val slots: Int,
) {
    private val awaiting = IdSet()

    init {
        for (id in 1..slots) awaiting.add(id)
    }

    /** Whether every PUBREL was answered. */
    val isDone: Boolean get() = awaiting.size == 0

    /** How many PUBRELs were written. */
    var written: Int = 0
        private set

    /** Writes the PUBRELs not yet written; false when there is no room for the next. */
    fun write(
        buf: WriteBuffer,
        wire: Wire<*>,
    ): Boolean {
        while (written < slots) {
            if (buf.remaining() < wire.ackSize(0)) return false
            wire.writeAck(buf, PacketType.PubRel, written + 1, 0)
            written++
        }
        return true
    }

    /** PUBCOMP for [id]: whether it answered a PUBREL written here and not answered before. */
    fun answered(id: Int): Boolean {
        if (id > written || id !in awaiting) return false
        awaiting.remove(id)
        return true
    }
}
