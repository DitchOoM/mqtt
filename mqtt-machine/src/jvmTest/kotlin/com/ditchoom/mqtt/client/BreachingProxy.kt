package com.ditchoom.mqtt.client

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Stands between one client and a real broker, and breaks a rule in the broker's name: after the broker's first bytes (the CONNACK) the
 * client gets [breach]. What the client sends goes on to the broker as it came, its end too: a finished stream as one, a reset as one.
 */
internal class BreachingProxy(
    private val broker: Pair<String, Int>,
    private val breach: ByteArray,
) : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val sent = ByteArrayOutputStream()
    val port: Int get() = listener.localPort

    @Volatile private var finished = false

    /** The last three bytes the client sent before it finished its stream in order. */
    fun finishedWith(): ByteArray {
        serving.join()
        check(finished) { "the client's stream was reset" }
        return sent.toByteArray().takeLast(3).toByteArray()
    }

    private val serving =
        thread(isDaemon = true) {
            listener.accept().use { client ->
                Socket(broker.first, broker.second).use { server ->
                    val down = thread(isDaemon = true) { down(server, client) }
                    up(client, server)
                    down.join()
                }
            }
        }

    private fun up(
        client: Socket,
        server: Socket,
    ) {
        val chunk = ByteArray(4096)
        try {
            while (true) {
                val n = client.getInputStream().read(chunk)
                if (n < 0) {
                    finished = true
                    return server.shutdownOutput()
                }
                sent.write(chunk, 0, n)
                server.getOutputStream().write(chunk, 0, n)
            }
        } catch (_: IOException) {
            server.setSoLinger(true, 0)
            server.close()
        }
    }

    private fun down(
        server: Socket,
        client: Socket,
    ) {
        val chunk = ByteArray(4096)
        try {
            val first = server.getInputStream().read(chunk)
            client.getOutputStream().write(chunk, 0, first)
            client.getOutputStream().write(breach)
            while (server.getInputStream().read(chunk) >= 0) Unit
            client.shutdownOutput()
        } catch (_: IOException) {
            // The other direction saw the same end and passes it on.
        }
    }

    override fun close() = listener.close()
}
