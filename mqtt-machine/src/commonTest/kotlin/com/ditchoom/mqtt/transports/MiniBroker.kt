package com.ditchoom.mqtt.transports

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.TcpConnection
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A small MQTT 3.1.1 broker for the transport tests: one handler per accepted byte connection, which any network can give it (the fake
 * network's, the operating system's). It keeps sessions by client id (subscriptions, and the messages that came while the client was away),
 * answers PUBLISH at the three QoS, SUBSCRIBE, PINGREQ and DISCONNECT, and sends every publish to the matching subscribers, the sender
 * too. It knows nothing of timers or limits: what the tests ask of the client is the only thing it is for.
 */
internal class MiniBroker {
    private class Held {
        val filters = LinkedHashMap<String, Int>()
        val queued = ArrayList<Published>()
        var link: Link? = null
        var nextId = 1
    }

    private class Published(
        val topic: String,
        val payload: ByteArray,
        val qos: Int,
    )

    private class Link(
        val connection: TcpConnection,
    )

    private val sessions = HashMap<String, Held>()
    private val lane = Mutex()

    /** Every CONNECT the broker answered: `clientId` and whether the session was present. */
    val connects = ArrayList<Pair<String, Boolean>>()

    /** Every PUBLISH the broker took from a client: `topic:text@qos`. */
    val taken = ArrayList<String>()

    /** The broker has this many open links now. */
    val links: Int get() = sessions.values.count { it.link != null }

    /** The broker ends every link, as a server that restarts does: its side says goodbye (a close). */
    suspend fun closeLinks() {
        val open =
            lane.withLock {
                sessions.values.mapNotNull { held -> held.link.also { held.link = null } }
            }
        for (link in open) link.connection.close()
    }

    /**
     * The broker's side resets every link, as a lost connection shows: no goodbye. [whileAway] is routed in the same step, so that it is
     * queued for the sessions that are away before any of them can dial again: [topic], text and QoS of a publish made by nobody here.
     */
    suspend fun cutLinks(whileAway: Triple<String, String, Int>? = null) {
        lane.withLock {
            for (held in sessions.values) {
                val link = held.link ?: continue
                held.link = null
                link.connection.abort()
            }
            if (whileAway != null) route(whileAway.first, whileAway.third, whileAway.second.encodeToByteArray())
        }
    }

    /** What an accepted connection runs. */
    suspend fun serve(connection: TcpConnection) {
        val link = Link(connection)
        var held: Held? = null
        var buffered = ByteArray(0)
        try {
            connection.readEach {
                val chunk = ByteArray(remaining)
                for (i in chunk.indices) chunk[i] = readByte()
                buffered += chunk
                while (true) {
                    val frame = frameAt(buffered) ?: break
                    buffered = buffered.copyOfRange(frame.length, buffered.size)
                    lane.withLock { held = handle(link, held, frame) }
                }
            }
        } finally {
            lane.withLock { held?.let { if (it.link === link) it.link = null } }
        }
    }

    private class Frame(
        val first: Int,
        val body: ByteArray,
        val length: Int,
    )

    private fun frameAt(bytes: ByteArray): Frame? {
        if (bytes.size < 2) return null
        var at = 1
        var length = 0
        var shift = 0
        while (true) {
            if (at >= bytes.size) return null
            val b = bytes[at++].toInt() and 0xff
            length += (b and 0x7f) shl shift
            if (b and 0x80 == 0) break
            shift += 7
        }
        if (bytes.size < at + length) return null
        return Frame(bytes[0].toInt() and 0xff, bytes.copyOfRange(at, at + length), at + length)
    }

    private suspend fun handle(
        link: Link,
        held: Held?,
        frame: Frame,
    ): Held? {
        when (frame.first ushr 4) {
            1 -> return connect(link, frame.body)
            3 -> publish(held ?: return held, link, frame)
            4 -> Unit // PUBACK of a message the broker sent
            5 -> send(link, 6 shl 4 or 2, frame.body.copyOfRange(0, 2)) // PUBREC: PUBREL
            6 -> send(link, 7 shl 4, frame.body.copyOfRange(0, 2)) // PUBREL: PUBCOMP
            7 -> Unit // PUBCOMP
            8 -> subscribe(held ?: return held, link, frame.body)
            10 -> {
                // UNSUBSCRIBE: the filters go, UNSUBACK answers.
                var at = 2
                while (at < frame.body.size) {
                    val n = frame.body[at].toInt() and 0xff shl 8 or (frame.body[at + 1].toInt() and 0xff)
                    held?.filters?.remove(frame.body.decodeToString(at + 2, at + 2 + n))
                    at += 2 + n
                }
                send(link, 11 shl 4, frame.body.copyOfRange(0, 2))
            }
            12 -> send(link, 13 shl 4, ByteArray(0)) // PINGREQ: PINGRESP
            14 -> {
                held?.link = null
                link.connection.close()
            }
        }
        return held
    }

    private suspend fun connect(
        link: Link,
        body: ByteArray,
    ): Held {
        var at = 0

        fun short(): Int = (body[at].toInt() and 0xff shl 8 or (body[at + 1].toInt() and 0xff)).also { at += 2 }

        val name = short() // the protocol name
        at += name
        at += 1 // the level
        val flags = body[at++].toInt() and 0xff
        at += 2 // keep alive
        val id = short().let { n -> body.decodeToString(at, at + n).also { at += n } }
        val clean = flags and 0x02 != 0
        val before = sessions[id]
        val present = before != null && !clean
        val held = if (present) before!! else Held().also { sessions[id] = it }
        // A link of this client that the broker still holds is the old one: this CONNECT takes the session over (MQTT-3.1.4-2).
        held.link?.connection?.abort()
        held.link = link
        connects += id to present
        send(link, 2 shl 4, byteArrayOf(if (present) 1 else 0, 0))
        val waiting = held.queued.toList()
        held.queued.clear()
        for (m in waiting) deliver(held, m)
        return held
    }

    private suspend fun publish(
        sender: Held,
        link: Link,
        frame: Frame,
    ) {
        val qos = frame.first shr 1 and 3
        val body = frame.body
        val topicLength = body[0].toInt() and 0xff shl 8 or (body[1].toInt() and 0xff)
        val topic = body.decodeToString(2, 2 + topicLength)
        var at = 2 + topicLength
        val id = if (qos > 0) body.copyOfRange(at, at + 2).also { at += 2 } else null
        val payload = body.copyOfRange(at, body.size)
        taken += "$topic:${payload.decodeToString()}@$qos"
        when (qos) {
            1 -> send(link, 4 shl 4, id!!)
            2 -> send(link, 5 shl 4, id!!)
        }
        route(topic, qos, payload)
    }

    private suspend fun route(
        topic: String,
        qos: Int,
        payload: ByteArray,
    ) {
        for (held in sessions.values) {
            val granted =
                held.filters.entries
                    .filter { matches(it.key, topic) }
                    .maxOfOrNull { it.value } ?: continue
            val m = Published(topic, payload, minOf(qos, granted))
            if (held.link != null) {
                deliver(held, m)
            } else if (m.qos > 0) {
                held.queued += m
            }
        }
    }

    private suspend fun deliver(
        held: Held,
        m: Published,
    ) {
        val link = held.link ?: return
        val topic = m.topic.encodeToByteArray()
        val head = byteArrayOf((topic.size shr 8).toByte(), topic.size.toByte())
        val id = if (m.qos > 0) held.nextId++.let { byteArrayOf((it shr 8).toByte(), it.toByte()) } else ByteArray(0)
        send(link, 3 shl 4 or (m.qos shl 1), head + topic + id + m.payload)
    }

    private suspend fun subscribe(
        held: Held,
        link: Link,
        body: ByteArray,
    ) {
        val granted = ArrayList<Byte>()
        var at = 2
        while (at < body.size) {
            val n = body[at].toInt() and 0xff shl 8 or (body[at + 1].toInt() and 0xff)
            val filter = body.decodeToString(at + 2, at + 2 + n)
            val qos = body[at + 2 + n].toInt() and 3
            held.filters[filter] = qos
            granted += qos.toByte()
            at += 3 + n
        }
        send(link, 9 shl 4, body.copyOfRange(0, 2) + granted.toByteArray())
        // Messages kept for this filter from an earlier link are not re-sent: the session keeps them in [Held.queued] only while it is away.
    }

    private suspend fun send(
        link: Link,
        first: Int,
        body: ByteArray,
    ) {
        var rest = body.size
        val length = ArrayList<Byte>()
        do {
            var digit = rest and 0x7f
            rest = rest shr 7
            if (rest > 0) digit = digit or 0x80
            length += digit.toByte()
        } while (rest > 0)
        val frame = byteArrayOf(first.toByte()) + length.toByteArray() + body
        val out = BufferFactory.Default.allocate(frame.size.bytes)
        for (b in frame) out.writeByte(b)
        out.resetForRead()
        val _ = link.connection.write(out)
    }

    private fun matches(
        filter: String,
        topic: String,
    ): Boolean {
        val f = filter.split('/')
        val t = topic.split('/')
        for ((i, level) in f.withIndex()) {
            if (level == "#") return true
            if (i >= t.size) return false
            if (level != "+" && level != t[i]) return false
        }
        return f.size == t.size
    }
}
