package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v311.ConnectReturnCode
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cause first, then the cure: what the server's CONNACK refusal says (its kind) decides whether the session dials again. A refusal
 * that may pass (the server is busy, unavailable) is dialled again after a backoff; one that no second try changes (bad credentials, a
 * banned client) is not, for ever, however long the clock runs. Held clock and scripted links: milliseconds, no broker.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ReconnectByKindTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** A CONNACK refusing the CONNECT for a reason that may pass (`kind.retry` is a second try). */
    internal abstract fun mayPass(): ReadBuffer

    /** A CONNACK refusing the CONNECT for good (a second try asks the same). */
    internal abstract fun forGood(): ReadBuffer

    @Test
    fun aRefusalThatMayPassIsDialledAgainAfterABackoff() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.dial()
            val first = r.transport.dials
            r.link.feed(mayPass())
            r.step()
            r.clock.advance(MINUTE)
            r.step()
            assertTrue(r.transport.waiting > 0, "the session never dialled again after a refusal that may pass (dials $first)")
        }

    @Test
    fun aRefusalForGoodIsNeverDialledAgain() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            r.dial()
            val first = r.transport.dials
            r.link.feed(forGood())
            r.step()
            repeat(10) {
                r.clock.advance(MINUTE)
                r.step()
            }
            assertEquals(0, r.transport.waiting, "a dial waits after a refusal for good")
            assertEquals(first, r.transport.dials, "the session dialled again after a refusal no second try changes")
        }

    private companion object {
        const val MINUTE = 60_000_000_000L
    }
}

class Mqtt311ReconnectByKindTests : ReconnectByKindTests<Unit>(V311) {
    override fun mayPass() = bytes { Mqtt311ConnAck(SessionPresent.Absent, ConnectReturnCode.ServerUnavailable).encodeInto(it) }

    override fun forGood() = bytes { Mqtt311ConnAck(SessionPresent.Absent, ConnectReturnCode.NotAuthorized).encodeInto(it) }
}

class Mqtt5ReconnectByKindTests : ReconnectByKindTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5) {
    override fun mayPass() = bytes { Mqtt5ConnAck(SessionPresent.Absent, ReasonCode.ServerBusy, ConnAckProperties.None).encodeInto(it) }

    override fun forGood() = bytes { Mqtt5ConnAck(SessionPresent.Absent, ReasonCode.Banned, ConnAckProperties.None).encodeInto(it) }
}
