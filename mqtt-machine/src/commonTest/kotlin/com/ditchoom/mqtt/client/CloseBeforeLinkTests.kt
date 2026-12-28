package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An app starts offline (or its dial never answers, or the first dial failed and the reconnect plan waits), publishes, subscribes, and
 * then its screen closes. Every caller is answered with what is true of it (it never left), the end returns in the time asked for
 * (virtual time: no sleeps), and none of the client's memory stays out.
 */
@OptIn(ExperimentalCoroutinesApi::class, EngineApi::class)
abstract class CloseBeforeLinkTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("close/before/link")
    private val filter = TopicFilter.of("close/before/link/#")

    private enum class Where {
        DialNeverAnswers,
        FirstDialFailedAndPlanWaits,

        /** As above, and the network monitor said that there is no network: the plan waits at its slowest pace. */
        NetworkSaysOffline,
    }

    /** What only a 5.0 client can ask for: each getter is what one request was answered. */
    internal open fun requestsOn(
        scope: TestScope,
        r: ClientRig<C>,
    ): List<() -> RequestResult<String>> = emptyList()

    private enum class Ending { GracefulClose, ImmediateEnd, OwnerCancelled }

    /** What the callers were answered, as the test saw it. */
    private class Callers {
        var qos0: Qos0PublishResult? = null
        var qos1: PublishResult? = null
        var qos2: PublishResult? = null
        var subscribed: SubscribeResult<Unit>? = null
        var ended = false
    }

    private fun TestScope.callersOn(r: ClientRig<C>): Callers {
        val c = Callers()
        backgroundScope.launch { c.qos0 = r.mqtt.publishAtMostOnce(topic, "zero".toReadBuffer()) }
        backgroundScope.launch { c.qos1 = r.mqtt.publish(topic, "one".toReadBuffer(), Confirmed.AtLeastOnce) }
        backgroundScope.launch { c.qos2 = r.mqtt.publish(topic, "two".toReadBuffer(), Confirmed.ExactlyOnce) }
        backgroundScope.launch { c.subscribed = r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
        r.step()
        return c
    }

    private fun run(
        where: Where,
        ending: Ending,
    ) = runTest {
        val audit = AuditedMemory(BufferFactory.Default)
        val r = ClientRig(proto, this, memory = audit)
        r.start()
        if (where != Where.DialNeverAnswers) {
            r.dial().lose()
            r.step()
        }
        if (where == Where.NetworkSaysOffline) {
            r.transport.redial.offline()
            r.step()
        }
        val c = callersOn(r)
        val requests = requestsOn(this, r)
        r.step()
        val ended =
            when (ending) {
                Ending.GracefulClose -> backgroundScope.launchAnswer { r.owned.endGracefully(ScopeEnd.BlockReturned, 5.seconds) }
                Ending.ImmediateEnd ->
                    backgroundScope.launchAnswer {
                        r.owned.endImmediately(
                            ScopeEnd.ShutdownCalled,
                            UnfinishedWhy.Immediate,
                        )
                    }
                Ending.OwnerCancelled ->
                    backgroundScope.launchAnswer {
                        r.owned.askClose()
                        r.owned.endGracefully(ScopeEnd.Cancelled, 5.seconds)
                    }
            }
        r.step()
        // Bounded: what the end may take (closeWithin, 5 s by default) and nothing more, however the plan waits.
        r.clock.advance(10_000_000_000L)
        r.step()
        runCatching { ended() }.onFailure { throw AssertionError("$ending in $where did not return within its limit", it) }
        assertNotNull(r.closed, "$ending in $where: the client did not end")
        assertIs<Qos0PublishResult.NotSent>(c.qos0, "$ending in $where: QoS 0 was ${c.qos0}")
        assertIs<PublishResult.NotSent>(c.qos1, "$ending in $where: QoS 1 was ${c.qos1}")
        assertIs<PublishResult.NotSent>(c.qos2, "$ending in $where: QoS 2 was ${c.qos2}")
        assertTrue(c.subscribed is SubscribeResult.NotSubscribed, "$ending in $where: subscribe was ${c.subscribed}")
        for (answer in requests) assertIs<RequestResult.NotSent>(answer(), "$ending in $where: a request")
        assertEquals(0, audit.live, "$ending in $where left buffers out: ${audit.describe()}")
    }

    @Test fun gracefulCloseWhileTheDialNeverAnswers() = run(Where.DialNeverAnswers, Ending.GracefulClose)

    @Test fun immediateEndWhileTheDialNeverAnswers() = run(Where.DialNeverAnswers, Ending.ImmediateEnd)

    @Test fun ownerCancelledWhileTheDialNeverAnswers() = run(Where.DialNeverAnswers, Ending.OwnerCancelled)

    @Test fun gracefulCloseWhileThePlanWaitsToDialAgain() = run(Where.FirstDialFailedAndPlanWaits, Ending.GracefulClose)

    @Test fun immediateEndWhileThePlanWaitsToDialAgain() = run(Where.FirstDialFailedAndPlanWaits, Ending.ImmediateEnd)

    @Test fun ownerCancelledWhileThePlanWaitsToDialAgain() = run(Where.FirstDialFailedAndPlanWaits, Ending.OwnerCancelled)

    @Test fun gracefulCloseWhileTheNetworkSaysOffline() = run(Where.NetworkSaysOffline, Ending.GracefulClose)

    @Test fun immediateEndWhileTheNetworkSaysOffline() = run(Where.NetworkSaysOffline, Ending.ImmediateEnd)

    @Test fun ownerCancelledWhileTheNetworkSaysOffline() = run(Where.NetworkSaysOffline, Ending.OwnerCancelled)
}

class Mqtt311CloseBeforeLinkTest : CloseBeforeLinkTests<Unit>(V311)

class Mqtt5CloseBeforeLinkTest : CloseBeforeLinkTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5) {
    override fun requestsOn(
        scope: TestScope,
        r: ClientRig<com.ditchoom.mqtt.v5.DisconnectReason>,
    ): List<() -> RequestResult<String>> {
        val mqtt = r.mqtt as Mqtt5
        val ask = TopicName.of("close/before/link/ask")
        val tracked = mqtt.requestTracked(ask, "three".toReadBuffer(), Confirmed.AtLeastOnce, RequestRig::text)
        return listOf(
            scope.backgroundScope.launchAnswer { mqtt.request(ask, "four".toReadBuffer(), Confirmed.ExactlyOnce, RequestRig::text) },
            scope.backgroundScope.launchAnswer { tracked.await() },
        )
    }
}
