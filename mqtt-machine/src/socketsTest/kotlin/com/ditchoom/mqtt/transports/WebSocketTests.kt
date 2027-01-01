@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import com.ditchoom.websocket.Subprotocol
import com.ditchoom.websocket.WebSocket
import com.ditchoom.websocket.WsRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

private fun request(host: String) = WsRequest(host, "/mqtt").withSubprotocol(Subprotocol.Mqtt)

/**
 * The transport set over a WebSocket (subprotocol `mqtt`) on TCP of the test kit's network: virtual time, no socket. The client is
 * `WebSocket.over(tcp, request)`, the broker's side is [WebSocketServerWire] on the accepted connection.
 */
private object FakeWebSocket : Ground {
    override fun test(body: suspend Bed.() -> Unit) =
        runTest {
            val net = FakeNetwork(this)
            val config = net.config()
            val broker = MiniBroker()
            val bound = CompletableDeferred<Unit>()
            net.host("broker.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = config) {
                            bound.complete(Unit)
                            serve { broker.serve(WebSocketServerWire(TcpWire(this))) }
                        }.fold({ }, { bound.completeExceptionally(AssertionError("not bound: $it")) })
                }
            }
            bound.await()
            val owner = ConnectionScope(backgroundScope, config)
            Bed(broker, owner, {
                WebSocket.over(net.transport(Dial("broker.test", Port(80)), ClientTls.Plaintext, config = config), request("broker.test"))
            }, backgroundScope, StandardTestDispatcher(testScheduler)).body()
        }
}

internal class WebSocketOverTheFakeNetworkTests : TransportSetTests(FakeWebSocket)

/** The same set over the operating system's sockets on the loopback: real time, a port the system picks. */
private object RealWebSocket : Ground {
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
                                serve { broker.serve(WebSocketServerWire(TcpWire(this))) }
                            }
                        // A bind that fails says so here; whoever waits for the port would wait for ever.
                        served.fold({ }, { bound.completeExceptionally(AssertionError("not bound: $it")) })
                    }
                val port = bound.await()
                val owner = ConnectionScope(this, config)
                Bed(broker, owner, {
                    WebSocket.over(
                        TcpConnection.transport(Dial("127.0.0.1", port), ClientTls.Plaintext, config = config),
                        request("127.0.0.1:$port"),
                    )
                }, this).body()
                serving.cancel()
            }
        }
}

internal class WebSocketOverTheOperatingSystemTests : TransportSetTests(RealWebSocket)
