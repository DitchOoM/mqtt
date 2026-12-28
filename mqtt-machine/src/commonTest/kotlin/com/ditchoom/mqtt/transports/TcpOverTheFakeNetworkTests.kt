@file:OptIn(InternalSocketApi::class, InternalIoApi::class, EngineApi::class)

package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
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
                    net.bindTcp(BindTo.anyAddress(Port(1883)), config) {
                        bound.complete(Unit)
                        serve { broker.serve(this) }
                    }
                }
            }
            bound.await()
            val owner = ConnectionScope(backgroundScope, config)
            Bed(broker, owner, { net.transport(Dial("broker.test", Port(1883)), config) }, backgroundScope, config.endWork).body()
        }
}

internal class TcpOverTheFakeNetworkTests : TransportSetTests(FakeTcp)
