package com.ditchoom.mqtt.transports

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.TcpConnection

/**
 * The far end of one byte connection as [MiniBroker] sees it: bytes in, bytes out, an orderly end and a cut. TCP, a WebSocket that the
 * broker's side upgraded and a QUIC stream each give one, so the broker is written once and the carrier is the only thing that changes.
 */
internal interface BrokerWire {
    /** Hands every chunk that arrives to [each], in order, and returns when the far side has ended (or the wire was cut). */
    suspend fun receive(each: suspend (ByteArray) -> Unit)

    /** Sends [bytes] as they are; the carrier may cut them into its own units. */
    suspend fun send(bytes: ByteArray)

    /** Says goodbye as the carrier does (a FIN, a close frame) and lets go. */
    suspend fun close()

    /** Cuts with no goodbye (a reset). */
    suspend fun abort()
}

/** What one end of a TCP connection is, bytes as they come. */
internal class TcpWire(
    private val connection: TcpConnection,
) : BrokerWire {
    override suspend fun receive(each: suspend (ByteArray) -> Unit) {
        val _ =
            connection.readEach {
                val chunk = ByteArray(remaining)
                for (i in chunk.indices) chunk[i] = readByte()
                each(chunk)
            }
    }

    override suspend fun send(bytes: ByteArray) {
        val out = BufferFactory.Default.allocate(bytes.size.bytes)
        for (b in bytes) out.writeByte(b)
        out.resetForRead()
        val _ = connection.write(out)
    }

    override suspend fun close() = connection.close()

    override suspend fun abort() = connection.abort()
}
