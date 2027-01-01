package com.ditchoom.mqtt.transports

import kotlin.io.encoding.Base64

/**
 * The server's side of one WebSocket (RFC 6455) over [under], which is a byte connection: it reads the upgrade request, answers 101 with the
 * subprotocol `mqtt` (refusing a request that does not offer it), then carries the payload of every data frame in, and every [send] out as one
 * binary frame. The websocket module is a client only, so this is the test's own: small, strict about what a client must do (masked frames), and
 * nothing more.
 */
internal class WebSocketServerWire(
    private val under: BrokerWire,
) : BrokerWire {
    override suspend fun receive(each: suspend (ByteArray) -> Unit) {
        var buffered = ByteArray(0)
        var upgraded = false
        under.receive { chunk ->
            buffered += chunk
            if (!upgraded) {
                val end = headEnd(buffered)
                if (end < 0) return@receive
                val head = buffered.decodeToString(0, end)
                buffered = buffered.copyOfRange(end + 4, buffered.size)
                if (!answerUpgrade(head)) {
                    under.abort()
                    return@receive
                }
                upgraded = true
            }
            while (true) {
                val frame = frameAt(buffered) ?: break
                buffered = buffered.copyOfRange(frame.length, buffered.size)
                when (frame.opcode) {
                    0, 1, 2 -> each(frame.payload)
                    8 -> {
                        sendFrame(8, frame.payload.copyOf(minOf(2, frame.payload.size)))
                        under.close()
                    }
                    9 -> sendFrame(10, frame.payload)
                    else -> Unit // a pong
                }
            }
        }
    }

    override suspend fun send(bytes: ByteArray) = sendFrame(2, bytes)

    override suspend fun close() {
        sendFrame(8, byteArrayOf(0x03, 0xe8.toByte())) // 1000
        under.close()
    }

    override suspend fun abort() = under.abort()

    private suspend fun answerUpgrade(head: String): Boolean {
        val fields =
            head
                .split("\r\n")
                .drop(1)
                .mapNotNull { line ->
                    line.indexOf(':').takeIf { it > 0 }?.let {
                        line.substring(0, it).trim().lowercase() to
                            line.substring(it + 1).trim()
                    }
                }.toMap()
        val key = fields["sec-websocket-key"] ?: return false
        if (fields["upgrade"]?.lowercase() != "websocket") return false
        if ("mqtt" !in (fields["sec-websocket-protocol"] ?: "").split(',').map { it.trim() }) return false
        val accept = Base64.encode(sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()))
        val answer =
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: mqtt\r\n\r\n"
        under.send(answer.encodeToByteArray())
        return true
    }

    private suspend fun sendFrame(
        opcode: Int,
        payload: ByteArray,
    ) {
        val head =
            when {
                payload.size < 126 -> byteArrayOf((0x80 or opcode).toByte(), payload.size.toByte())
                payload.size < 65536 -> byteArrayOf((0x80 or opcode).toByte(), 126, (payload.size shr 8).toByte(), payload.size.toByte())
                else ->
                    byteArrayOf((0x80 or opcode).toByte(), 127, 0, 0, 0, 0) +
                        byteArrayOf(
                            (payload.size shr 24).toByte(),
                            (payload.size shr 16).toByte(),
                            (payload.size shr 8).toByte(),
                            payload.size.toByte(),
                        )
            }
        under.send(head + payload)
    }

    private class Frame(
        val opcode: Int,
        val payload: ByteArray,
        val length: Int,
    )

    /** The next whole client frame at the start of [bytes], unmasked; a client frame that is not masked is refused (RFC 6455 section 5.1). */
    private fun frameAt(bytes: ByteArray): Frame? {
        if (bytes.size < 2) return null
        val opcode = bytes[0].toInt() and 0x0f
        check(bytes[1].toInt() and 0x80 != 0) { "a client frame must be masked" }
        var at = 2
        var size = bytes[1].toInt() and 0x7f
        if (size == 126) {
            if (bytes.size < 4) return null
            size = (bytes[2].toInt() and 0xff shl 8) or (bytes[3].toInt() and 0xff)
            at = 4
        } else if (size == 127) {
            if (bytes.size < 10) return null
            size =
                (bytes[6].toInt() and 0xff shl 24) or (bytes[7].toInt() and 0xff shl 16) or (bytes[8].toInt() and 0xff shl 8) or
                (bytes[9].toInt() and 0xff)
            at = 10
        }
        if (bytes.size < at + 4 + size) return null
        val mask = bytes.copyOfRange(at, at + 4)
        val payload = ByteArray(size) { i -> (bytes[at + 4 + i].toInt() xor mask[i % 4].toInt()).toByte() }
        return Frame(opcode, payload, at + 4 + size)
    }

    private fun headEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() && bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }
}

/** SHA-1 (FIPS 180-4), for the `Sec-WebSocket-Accept` of the upgrade: the common code of a test has no other. */
internal fun sha1(message: ByteArray): ByteArray {
    var h0 = 0x67452301
    var h1 = 0xEFCDAB89.toInt()
    var h2 = 0x98BADCFE.toInt()
    var h3 = 0x10325476
    var h4 = 0xC3D2E1F0.toInt()
    val padded =
        message + byteArrayOf(0x80.toByte()) + ByteArray((119 - message.size % 64) % 64) +
            ByteArray(8) { i -> ((message.size.toLong() * 8) ushr (56 - 8 * i)).toByte() }
    val w = IntArray(80)
    for (block in padded.indices step 64) {
        for (t in 0 until 16) {
            w[t] = (padded[block + 4 * t].toInt() and 0xff shl 24) or (padded[block + 4 * t + 1].toInt() and 0xff shl 16) or
                (padded[block + 4 * t + 2].toInt() and 0xff shl 8) or (padded[block + 4 * t + 3].toInt() and 0xff)
        }
        for (t in 16 until 80) w[t] = (w[t - 3] xor w[t - 8] xor w[t - 14] xor w[t - 16]).rotateLeft(1)
        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        for (t in 0 until 80) {
            val (f, k) =
                when {
                    t < 20 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    t < 40 -> (b xor c xor d) to 0x6ED9EBA1
                    t < 60 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                    else -> (b xor c xor d) to 0xCA62C1D6.toInt()
                }
            val temp = a.rotateLeft(5) + f + e + k + w[t]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = temp
        }
        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
    }
    return ByteArray(20) { i -> (listOf(h0, h1, h2, h3, h4)[i / 4] ushr (24 - 8 * (i % 4))).toByte() }
}
