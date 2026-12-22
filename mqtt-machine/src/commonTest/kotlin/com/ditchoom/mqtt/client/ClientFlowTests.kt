package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * The client over the session, for 3.1.1 and 5.0, with the test playing the broker on a virtual transport: publish
 * milestones and handles, in-order acknowledgement with stuck and failing handlers, the full-window deadlock, unmatched
 * messages, resubscription on a fresh session, redelivery after a lost link, and close.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ClientFlowTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val ok = 0

    // ── publish ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun qos0AnswersWrittenAndQos1AnswersAcked() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val q0 = backgroundScope.launchAnswer { r.mqtt.publish(TopicName.of("t/a"), payload("zero"), QoS.AtMostOnce) }
            r.step()
            assertSame(PublishState.Written, q0().fold({ it.milestone }, { it }))
            r.packets()
            val q1 = backgroundScope.launchAnswer { r.mqtt.publish(TopicName.of("t/a"), payload("one"), QOS1) }
            r.step()
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(proto.ack(PacketType.PubAck, id, ok))
            assertSame(PublishState.Acked, q1().fold({ it.milestone }, { it }))
        }

    @Test
    fun aTrackedQos2MovesQueuedSendingWrittenReceivedCompleted() =
        runTest {
            val r = ClientRig(proto, this)
            val handle =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(TopicName.of("t/a"), payload("two"), QoS.ExactlyOnce, Retain.NotRetained)
                }
            r.step()
            assertSame(PublishState.Queued, handle().state.value)
            r.live()
            assertSame(PublishState.Written, handle().state.value)
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(proto.ack(PacketType.PubRec, id, ok))
            assertSame(PublishState.Received, handle().state.value)
            assertEquals(listOf(r.ack(PacketType.PubRel, id)), r.packets())
            r.feed(proto.ack(PacketType.PubComp, id, ok))
            assertSame(PublishState.Completed, handle().state.value)
        }

    @Test
    fun aQos2AskedUntilReceivedAnswersAtPubRec() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val answer =
                backgroundScope.launchAnswer {
                    r.mqtt.publish(TopicName.of("t/a"), payload("two"), QoS.ExactlyOnce, Retain.NotRetained, PublishState.Received)
                }
            r.step()
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(proto.ack(PacketType.PubRec, id, ok))
            assertSame(PublishState.Received, answer().fold({ it.milestone }, { it }))
        }

    @Test
    fun aMilestoneTheQosNeverReachesIsRefusedAtTheCall() =
        runTest {
            val r = ClientRig(proto, this)
            val thrown =
                runCatching { r.mqtt.publish(TopicName.of("t/a"), payload("x"), QoS.AtMostOnce, Retain.NotRetained, PublishState.Acked) }
            assertIs<MilestoneOutOfReach>(thrown.exceptionOrNull())
        }

    @Test
    fun publishesWaitingWhenTheClientClosesFailClosed() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val answer = backgroundScope.launchAnswer { r.mqtt.publish(TopicName.of("t/a"), payload("one"), QOS1) }
            r.step()
            r.packets()
            r.mqtt.close()
            r.step()
            assertTrue(r.packets().last().startsWith("e0"), "DISCONNECT expected")
            r.link.finish() // the broker closes the connection after our DISCONNECT
            r.step()
            // It was written (a QoS 1 PUBLISH with no PUBACK): it may have arrived.
            val failure = assertIs<PublishSentNoAck>(answer().fold({ error("published: $it") }, { it }))
            assertSame(End.WeFinished, failure.why)
            assertIs<SessionState.Closed>(r.mqtt.state.value)
        }

    // ── inbound ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aQos1MessageIsAcknowledgedOnlyAfterItsHandlerReturns() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t/#"), QOS1))
            val release = CompletableDeferred<Unit>()
            val seen = ArrayList<String>()
            backgroundScope.launch {
                sub.readEach {
                    seen += it.topic.toString() + ":" + it.payload.readText(it.payload.remaining(), Charset.UTF8)
                    release.await()
                }
            }
            r.publishIn(q1(7), "t/a", "hello")
            assertEquals(listOf("t/a:hello"), seen)
            assertEquals(emptyList(), r.packets())
            release.complete(Unit)
            r.step()
            assertEquals(listOf(r.ack(PacketType.PubAck, 7)), r.packets())
        }

    @Test
    fun acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcks() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val slow = r.subscribed(MqttSubscribe(TopicFilter.of("slow"), QOS1))
            val fast = r.subscribed(MqttSubscribe(TopicFilter.of("fast"), QOS1))
            val release = CompletableDeferred<Unit>()
            var fastHandled = 0
            backgroundScope.launch { slow.readEach { release.await() } }
            backgroundScope.launch { fast.readEach { fastHandled++ } }
            r.publishIn(q1(1), "slow", "a")
            r.publishIn(q1(2), "fast", "b")
            assertEquals(1, fastHandled, "later messages are still delivered and handled")
            assertEquals(emptyList(), r.packets(), "the fast handler's ack waits behind the stuck one: no default timeout")
            r.clock.advance(3_600_000_000_000)
            r.step()
            assertEquals(emptyList(), r.packets())
            assertTrue(r.mqtt.delivery({ false }, { n, _ -> n == 2 }), "two unretired, visible on the client")
            release.complete(Unit)
            r.step()
            assertEquals(listOf(r.ack(PacketType.PubAck, 1), r.ack(PacketType.PubAck, 2)), r.packets())
            assertTrue(r.mqtt.delivery({ true }, { _, _ -> false }))
        }

    @Test
    fun aHandlerThatThrowsIsAcknowledgedWithAFailureAndReported() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QOS1))
            val failures = ArrayList<HandlerFailure>()
            backgroundScope.launch { r.mqtt.handlerFailures.collect { failures += it } }
            backgroundScope.launch { sub.readEach { throw IllegalStateException("boom") } }
            r.step()
            r.publishIn(q1(3), "t", "x")
            assertEquals(listOf(r.ack(PacketType.PubAck, 3, 0x80)), r.packets())
            val f = assertIs<HandlerFailure.Threw>(failures.single())
            assertEquals("t", f.topic.toString())
            assertEquals("boom", f.failure.cause.message)
        }

    @Test
    fun aHandlerPastItsBoundIsCancelledAndAcknowledgedWithAFailure() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QOS1).withHandlerBound(HandlerBound.Within(5.seconds)))
            val failures = ArrayList<HandlerFailure>()
            backgroundScope.launch { r.mqtt.handlerFailures.collect { failures += it } }
            backgroundScope.launch { sub.readEach { CompletableDeferred<Unit>().await() } }
            r.step()
            r.publishIn(q1(4), "t", "x")
            assertEquals(emptyList(), r.packets())
            advanceTimeBy(6.seconds)
            r.step()
            assertEquals(listOf(r.ack(PacketType.PubAck, 4, 0x80)), r.packets())
            assertIs<HandlerFailure.TimedOut>(failures.single())
        }

    @Test
    fun aQos2MessageGetsPubRecAfterItsHandlerAndPubCompForPubRel() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QoS.ExactlyOnce))
            var handled = 0
            backgroundScope.launch { sub.readEach { handled++ } }
            r.publishIn(q2(9), "t", "x")
            assertEquals(1, handled)
            assertEquals(listOf(r.ack(PacketType.PubRec, 9)), r.packets())
            r.feed(proto.ack(PacketType.PubRel, 9, ok))
            assertEquals(listOf(r.ack(PacketType.PubComp, 9)), r.packets())
        }

    @Test
    fun qos0ReachesTheHandlerAndIsNeverAcknowledged() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QoS.AtMostOnce))
            val seen = ArrayList<String>()
            backgroundScope.launch { sub.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            r.publishIn(Delivery.AtMostOnce, "t", "a")
            r.publishIn(Delivery.AtMostOnce, "t", "b")
            assertEquals(listOf("a", "b"), seen)
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun twoMatchingSubscriptionsEachHandleItAndOneAckLeavesAfterBoth() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val a = r.subscribed(MqttSubscribe(TopicFilter.of("t/+"), QOS1))
            val b = r.subscribed(MqttSubscribe(TopicFilter.of("t/#"), QOS1))
            val release = CompletableDeferred<Unit>()
            val seen = ArrayList<String>()
            backgroundScope.launch { a.readEach { seen += "a:" + it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            backgroundScope.launch {
                b.readEach {
                    seen += "b:" + it.payload.readText(it.payload.remaining(), Charset.UTF8)
                    release.await()
                }
            }
            r.publishIn(q1(5), "t/x", "m")
            assertEquals(listOf("a:m", "b:m"), seen.sorted())
            assertEquals(emptyList(), r.packets())
            release.complete(Unit)
            r.step()
            assertEquals(listOf(r.ack(PacketType.PubAck, 5)), r.packets())
        }

    @Test
    fun anUnmatchedMessageIsAcknowledgedAndCountedWithNoCatchAll() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.publishIn(q1(6), "nobody/listens", "x")
            assertEquals(listOf(r.ack(PacketType.PubAck, 6)), r.packets())
            assertEquals(1, r.mqtt.unmatched)
        }

    @Test
    fun anUnmatchedMessageGoesToTheCatchAllAndIsAcknowledgedAfterIt() =
        runTest {
            val caught = ArrayList<String>()
            val release = CompletableDeferred<Unit>()
            val settings =
                MqttSettings.Default.withUnmatched(
                    Unmatched.To {
                        caught += it.topic.toString()
                        release.await()
                    },
                )
            val r = ClientRig(proto, this, settings)
            r.live()
            r.publishIn(q1(6), "nobody/listens", "x")
            assertEquals(listOf("nobody/listens"), caught)
            assertEquals(emptyList(), r.packets())
            release.complete(Unit)
            r.step()
            assertEquals(listOf(r.ack(PacketType.PubAck, 6)), r.packets())
        }

    // ── links ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aFreshSessionAfterReconnectSubscribesAgain() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.subscribed(MqttSubscribe(TopicFilter.of("t/a"), QOS1))
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            val again = r.packets().single()
            assertEquals("82", again.substring(0, 2), "SUBSCRIBE again expected: $again")
            r.feed(proto.subAck(r.listId(again), QOS1))
        }

    @Test
    fun aResumedSessionDoesNotSubscribeAgain() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.subscribed(MqttSubscribe(TopicFilter.of("t/a"), QOS1))
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun aMessageQueuedWhenTheLinkDiesIsLeftToTheRedelivery() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QOS1))
            val release = CompletableDeferred<Unit>()
            val seen = ArrayList<String>()
            backgroundScope.launch {
                sub.readEach {
                    seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) + (if (it.duplicate) "(dup)" else "")
                    if (seen.size == 1) release.await()
                }
            }
            r.publishIn(q1(1), "t", "first")
            r.publishIn(q1(2), "t", "second")
            r.link.lose()
            r.step()
            release.complete(Unit)
            r.step()
            assertEquals(listOf("first"), seen, "the second was queued on the lost link: not handled there")
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            r.publishIn(q1(2).redelivered(), "t", "second")
            assertEquals(listOf("first", "second(dup)"), seen)
            assertEquals(listOf(r.ack(PacketType.PubAck, 2)), r.packets())
        }

    @Test
    fun closeSendsDisconnectAndEndsEveryStreamByUs() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QOS1))
            r.mqtt.close()
            r.step()
            assertTrue(r.packets().single().startsWith("e0"))
            r.link.finish()
            r.step()
            assertSame(End.WeFinished, r.closed?.last)
            assertSame(End.WeFinished, assertIs<StreamState.Ended>(sub.state.value).end)
        }

    @Test
    fun unsubscribeSendsUnsubscribeAndEndsTheStream() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QOS1))
            val answer = backgroundScope.launchAnswer { sub.unsubscribe() }
            r.step()
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2))
            assertIs<StreamState.Ended>(sub.state.value)
            r.feed(proto.unsubAck(r.listId(unsub)))
            assertEquals(Unit, answer().fold({ it }, { it }))
            r.publishIn(q1(8), "t", "late")
            assertEquals(listOf(r.ack(PacketType.PubAck, 8)), r.packets())
            assertEquals(1, r.mqtt.unmatched)
        }

    // ── a subscribe the caller leaves ───────────────────────────────────────────────────────────────────────────────

    /** One caller place: a place a cancelled subscribe kept shows as the next call never leaving. */
    private fun onePlace() = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))

    /** A SUBACK refusing its one filter (0x80) for packet [id]. */
    private fun refusingSubAck(id: Int) =
        com.ditchoom.mqtt.connection.bytes {
            it.writeByte(0x90.toByte())
            it.writeByte(if (proto === V311) 3 else 4)
            it.writeShort(id.toShort())
            if (proto !== V311) it.writeByte(0) // no properties
            it.writeByte(0x80.toByte())
        }

    /** Starts a subscribe to `t/#` and steps until its SUBSCRIBE is written; answers the job and that packet. */
    private fun ClientRig<C>.subscribing(scope: kotlinx.coroutines.CoroutineScope): Pair<kotlinx.coroutines.Job, String> {
        val job = scope.launch { mqtt.subscribe(MqttSubscribe(TopicFilter.of("t/#"), QOS1)) }
        step()
        val sub = packets().single()
        assertEquals("82", sub.substring(0, 2), "SUBSCRIBE expected: $sub")
        return job to sub
    }

    /** After the UNSUBSCRIBE for `t/#` is answered: no route is left, and the caller's place is free again. */
    private fun ClientRig<C>.takenBack(
        unsub: String,
        scope: kotlinx.coroutines.CoroutineScope,
    ) {
        assertEquals("a2", unsub.substring(0, 2), "UNSUBSCRIBE expected: $unsub")
        assertTrue(
            unsub.endsWith("t/#".encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }),
            unsub,
        )
        feed(proto.unsubAck(listId(unsub)))
        publishIn(q1(9), "t/b", "after")
        assertEquals(listOf(ack(PacketType.PubAck, 9)), packets())
        scope.launch { mqtt.publish(TopicName.of("x"), payload("next"), QOS1) }
        step()
        assertEquals("32", packets().single().substring(0, 2), "the next call has a place")
    }

    @Test
    fun aSubscribeCancelledBeforeItsSubAckRoutesNothingAndAGrantIsTakenBack() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            val (job, sub) = r.subscribing(backgroundScope)
            job.cancel()
            r.step()
            r.publishIn(q1(7), "t/a", "early")
            assertEquals(listOf(r.ack(PacketType.PubAck, 7)), r.packets(), "the route left with the caller")
            assertEquals(1, r.mqtt.unmatched)
            r.feed(proto.subAck(r.listId(sub), QOS1))
            r.takenBack(r.packets().single(), backgroundScope)
        }

    @Test
    fun aSubscribeCancelledBeforeARefusingSubAckSendsNothingMore() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            val (job, sub) = r.subscribing(backgroundScope)
            job.cancel()
            r.step()
            r.feed(refusingSubAck(r.listId(sub)))
            assertEquals(emptyList(), r.packets())
            backgroundScope.launch { r.mqtt.publish(TopicName.of("x"), payload("next"), QOS1) }
            r.step()
            assertEquals("32", r.packets().single().substring(0, 2), "the next call has a place")
        }

    @Test
    fun aSubAckReadInTheTurnTheCallerLeavesIsTakenBack() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            val (job, sub) = r.subscribing(backgroundScope)
            // The lane answers the caller, and the caller is cancelled before it runs again: the answer is dropped.
            r.link.feed(proto.subAck(r.listId(sub), QOS1))
            job.cancel()
            r.step()
            r.takenBack(r.packets().single(), backgroundScope)
        }

    @Test
    fun aCallerThatLeavesInTheTurnBeforeTheSubAckIsReadHasItsGrantTakenBack() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            val (job, sub) = r.subscribing(backgroundScope)
            job.cancel()
            r.link.feed(proto.subAck(r.listId(sub), QOS1))
            r.step()
            r.takenBack(r.packets().single(), backgroundScope)
        }
    // ── unbounded and huge waits ────────────────────────────────────────────────────────────────────────────────────

    /** A client whose monotonic clock has run for thirty years, as a long-lived host's can, waiting [connAck] for CONNACK. */
    private fun TestScope.waitingForConnAck(connAck: Duration): ClientRig<C> {
        val r = ClientRig(proto, this, MqttSettings.Default.withConnAckWithin(connAck))
        r.transport.advance(THIRTY_YEARS_NANOS)
        r.owner.start(r.mqtt) {
            r.owned = it
            backgroundScope.launch { r.closed = it.over.await() }
        }
        r.step()
        r.link = r.transport.open()
        check(r.link.writtenHex().startsWith("10")) { "CONNECT expected" }
        return r
    }

    private fun assertWaitsThenAccepts(
        connAck: Duration,
        first: Duration,
    ) = runTest {
        val r = waitingForConnAck(connAck)
        r.transport.advance(first.inWholeNanoseconds)
        r.step()
        assertTrue(!r.link.isEnded, "a CONNACK wait of $connAck gave up after $first")
        r.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
        assertIs<SessionState.Live>(r.mqtt.state.value)
    }

    @Test
    fun anInfiniteConnAckWaitNeverGivesUp() = assertWaitsThenAccepts(Duration.INFINITE, 1.days)

    @Test
    fun aHugeConnAckWaitNeverGivesUp() = assertWaitsThenAccepts(100_000.days, 1.days)

    @Test
    fun aFiniteConnAckWaitStillGivesUp() =
        runTest {
            val r = waitingForConnAck(15.seconds)
            r.transport.advance(15.seconds.inWholeNanoseconds)
            r.step()
            assertTrue(r.link.isEnded)
        }

    private fun assertCloseWaitsForTheBroker(closeWithin: Duration) =
        runTest {
            val r = ClientRig(proto, this, MqttSettings.Default.withCloseWithin(closeWithin))
            r.transport.advance(THIRTY_YEARS_NANOS)
            r.live()
            r.packets()
            r.mqtt.close()
            r.step()
            assertTrue(r.packets().last().startsWith("e0"), "DISCONNECT expected")
            r.transport.advance(1.days.inWholeNanoseconds)
            r.step()
            assertTrue(!r.link.isEnded, "a close wait of $closeWithin aborted the link after a day")
            r.link.finish()
            r.step()
            assertIs<SessionState.Closed>(r.mqtt.state.value)
        }

    @Test
    fun anInfiniteCloseWaitNeverAborts() = assertCloseWaitsForTheBroker(Duration.INFINITE)

    @Test
    fun aHugeCloseWaitNeverAborts() = assertCloseWaitsForTheBroker(100_000.days)

    @Test
    fun keepAliveZeroNeverPingsAndNeverTimesOut() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.packets()
            r.transport.advance(THIRTY_YEARS_NANOS)
            r.step()
            assertEquals(emptyList(), r.packets(), "keep-alive 0 is off: no PINGREQ")
            assertTrue(!r.link.isEnded)
            assertIs<SessionState.Live>(r.mqtt.state.value)
        }

    private companion object {
        const val THIRTY_YEARS_NANOS = 30L * 365 * 24 * 3600 * 1_000_000_000L
    }
}

class Mqtt311ClientTest : ClientFlowTests<Unit>(V311) {
    /**
     * The deadlock the contract must not have (3.1.1 over TCP): a window of one, a handler that publishes QoS 1 and
     * waits for its PUBACK, and a broker that sends the next message (past the window) before that PUBACK. The client
     * keeps reading: the PUBACK reaches the handler, its message is acknowledged, the held one is delivered.
     */
    @Test
    fun aHandlerAwaitingItsOwnPublishAckIsNotDeadlockedByAFullWindow() =
        runTest {
            val r = ClientRig(V311, this, MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(1)))
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("in"), QOS1))
            val answers = ArrayList<PublishState>()
            backgroundScope.launch {
                sub.readEach {
                    answers +=
                        r.mqtt
                            .publish(
                                TopicName.of("out"),
                                payload("reply"),
                                QOS1,
                            ).fold({ p -> p.milestone }, { f -> PublishState.Failed(f) })
                }
            }
            r.publishIn(q1(1), "in", "one")
            val reply = r.packets().single()
            r.publishIn(q1(2), "in", "two")
            r.feed(V311.ack(PacketType.PubAck, r.publishId(reply, "out"), 0))
            assertEquals(listOf<PublishState>(PublishState.Acked), answers.take(1))
            val written = r.packets()
            assertEquals(r.ack(PacketType.PubAck, 1), written.first())
            val second = r.publishId(written[1], "out")
            r.feed(V311.ack(PacketType.PubAck, second, 0))
            assertEquals(listOf(r.ack(PacketType.PubAck, 2)), r.packets())
            assertEquals(2, answers.size)
        }
}

class Mqtt5ClientTest : ClientFlowTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5) {
    private fun aliased(
        topic: String,
        alias: Int,
        text: String,
    ) = com.ditchoom.mqtt.connection.bytes {
        com.ditchoom.mqtt.wire.Mqtt5Publish.encodeInto(
            it,
            Delivery.AtMostOnce,
            Retain.NotRetained,
            topic,
            com.ditchoom.mqtt.wire.PublishProperties.None
                .withTopicAlias(
                    com.ditchoom.mqtt.v5.TopicAlias
                        .of(alias),
                ),
            payload(text),
        )
    }

    @Test
    fun anAliasedPublishReachesTheSubscriptionItsResolvedNameMatches() =
        runTest {
            val r = ClientRig(V5, this, topicAliasMaximum = 4)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("sensors/#"), QoS.AtMostOnce))
            val seen = ArrayList<String>()
            backgroundScope.launch {
                sub.readEach { seen += it.topic.toString() + ":" + it.payload.readText(it.payload.remaining(), Charset.UTF8) }
            }
            r.feed(aliased("sensors/a", 2, "one"))
            r.feed(aliased("", 2, "two"))
            r.feed(aliased("other/b", 3, "unmatched"))
            r.feed(aliased("", 3, "also unmatched"))
            assertEquals(listOf("sensors/a:one", "sensors/a:two"), seen)
            assertEquals(2L, r.mqtt.unmatched)
        }
}
