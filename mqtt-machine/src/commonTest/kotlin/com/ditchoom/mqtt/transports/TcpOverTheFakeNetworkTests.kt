@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/** The transport set over TCP on the test kit's network: virtual time, no socket, the same code as the real thing. */
private object FakeTcp : Ground {
    override fun test(body: suspend Bed.() -> Unit) =
        runTest {
            val net = FakeNetwork(this)
            val config = net.config()
            val broker = MiniBroker()
            val bound = CompletableDeferred<Unit>()
            net.host("broker.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(1883)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        serve { broker.serve(TcpWire(this)) }
                    }
                }
            }
            bound.await()
            val owner = ConnectionScope(backgroundScope, config)
            Bed(broker, owner, {
                net.transport(Dial("broker.test", Port(1883)), ClientTls.Plaintext, config = config)
            }, backgroundScope, StandardTestDispatcher(testScheduler)).body()
        }
}

internal class TcpOverTheFakeNetworkTests : TransportSetTests(FakeTcp)
