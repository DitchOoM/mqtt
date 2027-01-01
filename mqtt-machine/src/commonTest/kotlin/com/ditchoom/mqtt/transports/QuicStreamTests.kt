@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.transports

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.streamTransport
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/** One end of a QUIC stream as the broker sees it. A reset ends both directions of it. */
private class QuicWire(
    private val stream: QuicStream,
) : BrokerWire {
    override suspend fun receive(each: suspend (ByteArray) -> Unit) {
        val _ =
            stream.readEach {
                val chunk = ByteArray(remaining)
                for (i in chunk.indices) chunk[i] = readByte()
                each(chunk)
            }
    }

    override suspend fun send(bytes: ByteArray) {
        val out = BufferFactory.Default.allocate(bytes.size.bytes)
        for (b in bytes) out.writeByte(b)
        out.resetForRead()
        val _ = stream.write(out)
    }

    override suspend fun close() {
        val _ = stream.closeWrite()
    }

    override suspend fun abort() {
        stream.reset(CUT)
        stream.stop(CUT)
    }

    private companion object {
        val CUT = QuicAppErrorCode(0x5)
    }
}

/**
 * The transport set over ONE QUIC stream of a connection on the loopback (quic-quiche, the test certificate, ALPN `mqtt`): the client runs on
 * `connection.streamTransport()`, and every link the client dials is the next bidirectional stream of that one connection. Real time and a
 * port the system picks; a bind or a dial that fails fails the test.
 */
private object RealQuic : Ground {
    override fun test(body: suspend Bed.() -> Unit) =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                val config = TransportConfig.Default
                val owner = ConnectionScope(this, config)
                try {
                    val broker = MiniBroker()
                    val alpn = Alpn("mqtt")
                    val tls =
                        QuicTlsConfig.of(
                            TlsIdentity.pem(QuicTestCertificate.CERT_PEM.toReadBuffer(), QuicTestCertificate.KEY_PEM.toReadBuffer()),
                        )
                    val listener =
                        owner
                            .bindQuic(
                                Quiche,
                                BindTo.loopback(LocalPort.Ephemeral),
                                alpn,
                                tls,
                            ).fold({ it }, { throw AssertionError("not bound: $it") })
                    val serving =
                        launch {
                            listener.serve {
                                val _ =
                                    acceptEachStream {
                                        val stream: QuicIncomingStream = this
                                        if (stream is QuicStream) broker.serve(QuicWire(stream))
                                    }
                            }
                        }
                    val trusted =
                        TrustedRoots
                            .only(
                                QuicTestCertificate.CERT_PEM.toReadBuffer(),
                            ).fold({ it }, { throw AssertionError("no trust anchor: $it") })
                    val options = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Required.Default.withRoots(trusted))
                    val connection =
                        owner
                            .connectQuic(Quiche, Dial("127.0.0.1", listener.port), alpn, options)
                            .fold({ it }, { throw AssertionError("not connected: $it") })
                    Bed(broker, owner, { connection.streamTransport() }, this).body()
                    serving.cancel()
                } finally {
                    withContext(NonCancellable) { owner.shutdown(Shutdown.Immediate) }
                }
            }
        }
}

internal class QuicStreamTests : TransportSetTests(RealQuic)
