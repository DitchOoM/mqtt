@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.End
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.call.StreamState
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The owner tree (decision M13): a `ConnectionScope` owns the `Mqtt` client, which is the MQTT session, which owns its
 * subscriptions and its publishes. The link is a state of the client, never an object of its own. Opened with the public
 * `connectMqtt`, on virtual time: the owner reads the transport's clock and does its ending work on the test's dispatcher.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnerTreeTest {
    private val proto = V311

    private class World(
        val test: TestScope,
    ) {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val owner = TestOwner(test, clock)

        fun step() = test.testScheduler.runCurrent()
    }

    private suspend fun World.open(
        scope: ConnectionScope,
        settings: MqttSettings = MqttSettings.Default,
    ): Mqtt =
        scope
            .connectMqtt(
                transport,
                Mqtt311Connect("owner-tree").withKeepAlive(KeepAlive.seconds(0)).withSessionPolicy(SessionPolicy.AlwaysClean),
                settings,
                pump = owner.dispatcher,
            ).fold({ it }, { error("not opened: $it") })

    /** The first link of [world], answered with CONNACK: the client is live. */
    private fun live(world: World): MachineHarness {
        world.step()
        val link = world.transport.open()
        check(link.writtenHex().startsWith("10")) { "CONNECT expected" }
        link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        world.step()
        return link
    }

    /**
     * A world, an owner over its virtual clock that ends gracefully within 2 s when [service] (what an app's own scope would be) ends,
     * and that [service].
     */
    private fun TestScope.fresh(): Triple<World, ConnectionScope, CoroutineScope> {
        val world = World(this)
        val service = CoroutineScope(SupervisorJob())
        return Triple(world, ConnectionScope(service, world.owner.config, OnThrow.Cut, Shutdown.Graceful(2.seconds)), service)
    }

    @Test
    fun cancellingTheScopeEndsTheSessionGracefullyWithinItsBound() =
        runTest {
            val (world, net, service) = fresh()
            val mqtt = world.open(net)
            val link = live(world)
            link.discardOutput()
            service.cancel()
            world.step()
            // Cancel is graceful: DISCONNECT (3.1.1 and 5.0 section 3.14) leaves; the broker has not closed yet.
            assertTrue(link.writtenHex().startsWith("e0"), "DISCONNECT expected")
            assertIs<SessionState.Closing>(mqtt.state.value)
            // Still inside the 2 s bound: the link is up and the owner still ending.
            world.transport.advance(1_900.milliseconds.inWholeNanoseconds)
            world.step()
            assertTrue(!link.isEnded, "the bound is 2 s")
            // The bound passes: the link is aborted and the end reports nothing left.
            world.transport.advance(200.milliseconds.inWholeNanoseconds)
            world.step()
            assertTrue(link.isEnded, "past the bound the link is cut")
            assertSame(ShutdownReport.Clean, net.awaitEnd())
            assertSame(End.WeFinished, assertIs<SessionState.Closed>(mqtt.state.value).last)
        }

    @Test
    fun aGracefulShutdownEndsWhenTheBrokerClosesAfterDisconnect() =
        runTest {
            val (world, net, _) = fresh()
            val mqtt = world.open(net)
            val link = live(world)
            link.discardOutput()
            val report = async { net.shutdown(Shutdown.Graceful(5.seconds)) }
            world.step()
            assertTrue(link.writtenHex().startsWith("e0"), "DISCONNECT expected")
            link.finish() // the broker closes the connection after DISCONNECT
            world.step()
            assertSame(ShutdownReport.Clean, report.await())
            assertSame(End.WeFinished, assertIs<SessionState.Closed>(mqtt.state.value).last)
        }

    @Test
    fun anImmediateShutdownCutsTheLinkAndSaysWhatItLeft() =
        runTest {
            val (world, net, _) = fresh()
            val mqtt = world.open(net)
            val link = live(world)
            link.discardOutput()
            val published = async { mqtt.publish(TopicName.of("a/b"), "x".toReadBuffer(), Confirmed.AtLeastOnce) }
            world.step()
            val report = async { net.shutdown(Shutdown.Immediate) }
            world.step()
            // Nothing waited: no virtual time passed, and the unacknowledged publish is cut with the link.
            assertTrue(link.isEnded, "the link is cut at once")
            val left = assertIs<ShutdownReport.Incomplete>(report.await())
            assertEquals(1, left.unfinished.size)
            assertEquals(1, assertIs<MqttUnfinished>(left.unfinished.single()).unsettled)
            assertIs<PublishResult.SentNoAck>(published.await(), "the publish is told it may have arrived")
            assertIs<SessionState.Closed>(mqtt.state.value)
        }

    @Test
    fun theLinkDroppingIsAStateChangeOnTheSameClient() =
        runTest {
            val (world, net, _) = fresh()
            val mqtt = world.open(net)
            val first = live(world)
            assertIs<SessionState.Live>(mqtt.state.value)
            first.lose()
            world.step()
            // The link is gone; the client is still here, waiting to dial again, and the owner still holds it.
            assertIs<SessionState.Waiting>(mqtt.state.value)
            assertIs<com.ditchoom.transport.ScopeState.Open>(net.state)
            world.transport.advance(60.seconds.inWholeNanoseconds)
            world.step()
            val second = world.transport.open()
            check(second.writtenHex().startsWith("10")) { "CONNECT expected on the new link" }
            second.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            world.step()
            assertIs<SessionState.Live>(mqtt.state.value)
            // The same object, now over another link; a publish goes out on it.
            second.discardOutput()
            val published = async { mqtt.publishAtMostOnce(TopicName.of("a/b"), "x".toReadBuffer()) }
            world.step()
            assertTrue(second.writtenHex().startsWith("30"), "the PUBLISH leaves on the second link")
            assertTrue(published.isCompleted)
        }

    @Test
    fun aSubscriptionEndsWhenItsOwnerEnds() =
        runTest {
            val (world, net, _) = fresh()
            val mqtt = world.open(net)
            val link = live(world)
            link.discardOutput()
            val request = MqttSubscribe(TopicFilter.of("t/#"), QoS.AtLeastOnce)
            val asked = async { mqtt.core.subscribe(request) }
            world.step()
            val sub = link.writtenHex()
            assertEquals("8", sub.substring(0, 1), "SUBSCRIBE expected: $sub")
            link.feed(proto.subAck(sub.substring(4, 8).toInt(16), QoS.AtLeastOnce))
            world.step()
            val subscription = asked.await().fold({ it }, { error("refused: $it") })
            assertIs<StreamState.Open>(subscription.state.value)
            val report = async { net.shutdown() }
            world.step()
            link.finish()
            world.step()
            assertSame(ShutdownReport.Clean, report.await())
            assertSame(End.WeFinished, assertIs<StreamState.Ended>(subscription.state.value).end)
        }

    @Test
    fun closeEndsOneClientGracefullyWithTheSettingsBoundAndLeavesTheOwnerOpen() =
        runTest {
            val (world, net, _) = fresh()
            val settings = MqttSettings.Default.withCloseWithin(3.seconds)
            val mqtt = world.open(net, settings)
            val link = live(world)
            link.discardOutput()
            mqtt.close()
            world.step()
            // Graceful: DISCONNECT leaves, the link stays up for the settings' bound (not the owner's 2 s), then is aborted.
            assertTrue(link.writtenHex().startsWith("e0"), "DISCONNECT expected")
            world.transport.advance(2_900.milliseconds.inWholeNanoseconds)
            world.step()
            assertTrue(!link.isEnded, "the bound is the settings' 3 s")
            world.transport.advance(200.milliseconds.inWholeNanoseconds)
            world.step()
            assertTrue(link.isEnded)
            assertSame(End.WeFinished, assertIs<SessionState.Closed>(mqtt.state.value).last)
            // The client left its owner on its own: the owner is still open and has nothing to end.
            assertIs<com.ditchoom.transport.ScopeState.Open>(net.state)
            assertSame(ShutdownReport.Clean, net.shutdown(Shutdown.Immediate))
        }

    @Test
    fun anOwnerThatEndedRefusesToOpenAClient() =
        runTest {
            val (world, net, _) = fresh()
            assertSame(ShutdownReport.Clean, net.shutdown())
            val refused =
                net.connectMqtt(
                    world.transport,
                    Mqtt311Connect("late").withSessionPolicy(SessionPolicy.AlwaysClean),
                    MqttSettings.Default,
                    pump = world.owner.dispatcher,
                )
            assertTrue(refused.fold({ false }, { it is ScopeEnded }), "ScopeEnded, and nothing was dialled")
        }

    @Test
    fun theBlockFormEndsTheClientWithTheBlockAndCutsAfterAThrow() =
        runTest {
            val world = World(this)
            var seen: Mqtt? = null
            val cause = IllegalStateException("on purpose")
            val thrown =
                async {
                    runCatching {
                        connectionScope(world.owner.config) {
                            connectMqtt(
                                world.transport,
                                Mqtt311Connect("block").withKeepAlive(KeepAlive.seconds(0)).withSessionPolicy(SessionPolicy.AlwaysClean),
                                pump = world.owner.dispatcher,
                            ) {
                                seen = this
                                state.first { it is SessionState.Live }
                                throw cause
                            }
                        }
                    }
                }
            world.step()
            val link = world.transport.open()
            link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            world.step()
            assertSame(cause, thrown.await().exceptionOrNull())
            // OnThrow.Cut: the link is cut, no goodbye, and the client is over.
            assertTrue(link.isEnded)
            assertIs<SessionState.Closed>(assertNotNull(seen).state.value)
        }

    @Test
    fun anMqtt5ClientOpensOnTheSameOwner() =
        runTest {
            val (world, net, _) = fresh()
            val mqtt5 =
                net
                    .connectMqtt5(
                        world.transport,
                        Mqtt5Connect("five").withKeepAlive(KeepAlive.seconds(0)),
                        pump = world.owner.dispatcher,
                    ).fold({ it }, { error("not opened: $it") })
            val asMqtt: Mqtt = mqtt5
            world.step()
            assertIs<SessionState.Connecting>(asMqtt.state.value)
            world.transport.open().feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
            world.step()
            assertIs<SessionState.Live>(asMqtt.state.value)
            val report = async { net.shutdown(Shutdown.Immediate) }
            world.step()
            assertSame(ShutdownReport.Clean, report.await())
        }
}
