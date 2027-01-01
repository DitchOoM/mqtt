package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/** The same set over the operating system's sockets on the loopback: real time, a port the system picks. */
private object RealTcp : Ground {
    override fun test(body: suspend Bed.() -> Unit) =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                val config = TransportConfig.Default
                val broker = MiniBroker()
                val bound = CompletableDeferred<Port>()
                val serving =
                    launch {
                        val served =
                            bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext, config = config) {
                                bound.complete(port)
                                serve { broker.serve(TcpWire(this)) }
                            }
                        // A bind that fails says so here; whoever waits for the port would wait for ever.
                        served.fold({ }, { bound.completeExceptionally(AssertionError("not bound: $it")) })
                    }
                val port = bound.await()
                val owner = ConnectionScope(this, config)
                Bed(broker, owner, { TcpConnection.transport(Dial("127.0.0.1", port), ClientTls.Plaintext, config = config) }, this).body()
                serving.cancel()
            }
        }
}

internal class TcpOverTheOperatingSystemTests : TransportSetTests(RealTcp)
