package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A subscription its caller left before the broker could have heard of it is never sent, and one the broker may hold
 * is taken back at most once. Owner requirement (2026-12-21): subscribe while offline, the caller's scope is cancelled,
 * the device comes online: nothing is sent for that subscription.
 *
 * What decides is what was really WRITTEN on a link and whether the session resumed (`sessionPresent`):
 *  - never written: nobody reads the filter when the lane is about to write it, so it is dropped (MQTT 3.1.1 4.4 / 5.0 4.4:
 *    only PUBLISH and PUBREL are resent on a reconnect, so nothing is owed to the broker for a packet it never saw);
 *  - written, no SUBACK, the link was lost: the broker may hold the filter if it kept the session (Session Present), so
 *    one UNSUBSCRIBE follows and no second SUBSCRIBE; with a fresh session it holds nothing (3.1.1 3.1.2.4 / 5.0 4.1: the
 *    server's session state holds the subscriptions) and nothing is sent. The old packet identifier is free for reuse:
 *    no SUBACK for the old link's SUBSCRIBE can arrive on the new one (4.4.0-1 resends PUBLISH and PUBREL only).
 *
 * Every row also checks that the caller's place went back exactly once (a second release would throw, a missing one
 * shows as an unsettled operation) and that the filter's bytes went back to the memory they were made in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class OfflineCancelTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = "offline/cancel/filter/of/its/own/length/#"
    private val filterBytes = filter.length

    /** One caller place: a place that is not given back shows as the next call never leaving. */
    private fun onePlace() = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))

    private class Books(
        val audit: AuditedMemory = AuditedMemory(BufferFactory.Default),
    )

    private fun rig(
        scope: kotlinx.coroutines.test.TestScope,
        books: Books,
        settings: MqttSettings = MqttSettings.Default,
    ) = ClientRig(proto, scope, settings, memory = books.audit)

    private fun ClientRig<C>.subscribeAsync(
        scope: CoroutineScope,
        text: String = filter,
    ): Job {
        val job = scope.launch { mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(text), QOS1)) }
        step()
        return job
    }

    /** The caller's places are all back, and the filter's bytes too. */
    private fun ClientRig<C>.assertGivenBack(books: Books) {
        assertEquals(0, mqtt.core.unsettled(), "every caller's place went back")
        assertEquals(0, books.audit.live(filterBytes), "the filter's bytes went back")
    }

    /** A call that needs the one caller place works: the place the subscribe held is free again. */
    private fun ClientRig<C>.assertPlaceFree(scope: CoroutineScope) {
        scope.launch { mqtt.publish(TopicName.of("x"), payload("next"), Confirmed.AtLeastOnce) }
        step()
        val publish = packets().single()
        assertEquals("32", publish.substring(0, 2), "the next call has a place")
        feed(proto.ack(PacketType.PubAck, publishId(publish, "x"), 0))
    }

    // ── never written ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aSubscribeCancelledWhileOfflineIsNeverSentWhenTheLinkComesUp() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.start()
            val job = r.subscribeAsync(backgroundScope)
            job.cancel()
            r.step()
            r.reconnect()
            assertEquals(emptyList(), r.packets(), "nothing for a subscription nobody waits for")
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun severalReadersOfOneFilterQueuedOfflineAllLeaveAndNothingIsSent() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.start()
            val jobs = List(3) { r.subscribeAsync(backgroundScope) }
            for (j in jobs) j.cancel()
            r.step()
            r.reconnect()
            assertEquals(emptyList(), r.packets())
            r.assertGivenBack(books)
        }

    @Test
    fun theSenderLeavesAndAReaderThatJoinedItStaysSoOneSubscribeGoesOut() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.start()
            val sender = r.subscribeAsync(backgroundScope)
            var stayed: Result<*>? = null
            backgroundScope.launch { stayed = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QOS1)) } }
            r.step()
            sender.cancel()
            r.step()
            r.reconnect()
            val sub = r.packets().single()
            assertEquals("82", sub.substring(0, 2))
            r.feed(proto.subAck(r.listId(sub), QOS1))
            assertTrue(stayed!!.isSuccess, "the reader that stayed is granted")
            assertEquals(emptyList(), r.packets(), "no UNSUBSCRIBE: somebody reads the filter")
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aJoinerLeavesAndTheSenderStaysSoOneSubscribeGoesOut() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.start()
            var kept: Result<*>? = null
            backgroundScope.launch { kept = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QOS1)) } }
            r.step()
            val joiner = r.subscribeAsync(backgroundScope)
            joiner.cancel()
            r.step()
            r.reconnect()
            val sub = r.packets().single()
            assertEquals("82", sub.substring(0, 2))
            r.feed(proto.subAck(r.listId(sub), QOS1))
            assertTrue(kept!!.isSuccess)
            assertEquals(emptyList(), r.packets())
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aReaderLeavesThenAnotherSubscribesTheSameFilterOfflineAndOneSubscribeGoesOut() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.start()
            val a = r.subscribeAsync(backgroundScope)
            a.cancel()
            r.step()
            var b: Result<*>? = null
            backgroundScope.launch { b = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QOS1)) } }
            r.step()
            r.reconnect()
            val sub = r.packets().single()
            assertEquals("82", sub.substring(0, 2))
            r.feed(proto.subAck(r.listId(sub), QOS1))
            assertTrue(b!!.isSuccess, "the second reader is granted by the one SUBSCRIBE")
            assertEquals(emptyList(), r.packets(), "the first reader's leaving took nothing back: the second reads the filter")
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aSubscribeThatLeavesThenAnotherAfterTheLinkIsUpIsSentOnce() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.start()
            r.subscribeAsync(backgroundScope).cancel()
            r.step()
            r.reconnect()
            assertEquals(emptyList(), r.packets())
            val again = r.subscribeAsync(backgroundScope)
            val sub = r.packets().single()
            assertEquals("82", sub.substring(0, 2), "a new subscribe to the dropped filter is asked for afresh")
            r.feed(proto.subAck(r.listId(sub), QOS1))
            assertTrue(again.isCompleted)
            assertEquals(0, r.mqtt.core.unsettled())
        }

    // ── cancel against the link coming up, and against the lane writing ─────────────────────────────────────────────

    @Test
    fun aSubscribeCancelledWhileTheLinkWaitsForItsConnAckIsNeverSent() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.start()
            val job = r.subscribeAsync(backgroundScope)
            r.dial() // the lane took the SUBSCRIBE in (it ran), CONNECT is out, CONNACK is not in
            job.cancel()
            r.step()
            r.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            assertEquals(emptyList(), r.packets())
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aCallerCancelledInTheTurnTheConnAckIsReadSendsNothing() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.start()
            val job = r.subscribeAsync(backgroundScope)
            r.dial()
            // The caller leaves, and the lane reads CONNACK and decides what to write before the caller's coroutine runs again.
            job.cancel()
            r.link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            r.step()
            assertEquals(emptyList(), r.packets())
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aCallerCancelledAfterTheLaneWroteTheSubscribeHasItsGrantTakenBack() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.start()
            val job = r.subscribeAsync(backgroundScope)
            r.dial()
            r.link.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            r.step()
            val sub = r.packets().single()
            assertEquals("82", sub.substring(0, 2), "written in the turn CONNACK was read")
            job.cancel()
            r.step()
            r.feed(proto.subAck(r.listId(sub), QOS1))
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "written, so the grant is taken back")
            r.feed(proto.unsubAck(r.listId(unsub)))
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    // ── written, then the link was lost ─────────────────────────────────────────────────────────────────────────────

    /** A SUBSCRIBE written on a live link, the link lost before its SUBACK, the caller gone: returns the first SUBSCRIBE's identifier. */
    private fun ClientRig<C>.writtenThenLostThenLeft(
        scope: CoroutineScope,
        leaveBeforeTheLoss: Boolean,
    ): Int {
        live()
        val job = subscribeAsync(scope)
        val sub = packets().single()
        assertEquals("82", sub.substring(0, 2))
        if (leaveBeforeTheLoss) {
            job.cancel()
            step()
        }
        link.lose()
        step()
        if (!leaveBeforeTheLoss) {
            job.cancel()
            step()
        }
        clock.advance(60_000_000_000)
        step()
        return listId(sub)
    }

    @Test
    fun aWrittenSubscribeWhoseCallerLeftWhileOfflineIsTakenBackOnceWhenTheSessionResumes() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.writtenThenLostThenLeft(backgroundScope, leaveBeforeTheLoss = false)
            r.reconnect(SessionPresent.Present)
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "one UNSUBSCRIBE, no second SUBSCRIBE: the broker may hold the first")
            r.feed(proto.unsubAck(r.listId(unsub)))
            assertEquals(emptyList(), r.packets())
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aWrittenSubscribeWhoseCallerLeftBeforeTheLossIsTakenBackOnceWhenTheSessionResumes() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.writtenThenLostThenLeft(backgroundScope, leaveBeforeTheLoss = true)
            r.reconnect(SessionPresent.Present)
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2))
            r.feed(proto.unsubAck(r.listId(unsub)))
            assertEquals(emptyList(), r.packets())
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aWrittenSubscribeWhoseCallerLeftWhileOfflineSendsNothingWhenTheBrokerLostTheSession() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            r.writtenThenLostThenLeft(backgroundScope, leaveBeforeTheLoss = false)
            r.reconnect(SessionPresent.Absent)
            assertEquals(emptyList(), r.packets(), "a fresh session holds nothing to take back")
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aWrittenSubscribeWhoseCallerStaysIsSentAgainOnAResumedSession() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.live()
            var answer: Result<*>? = null
            backgroundScope.launch { answer = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QOS1)) } }
            r.step()
            val first = r.packets().single()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            val again = r.packets().single()
            assertEquals(first, again, "a caller that still waits keeps its SUBSCRIBE, as it was")
            r.feed(proto.subAck(r.listId(again), QOS1))
            assertTrue(answer!!.isSuccess)
        }

    // ── a raise nobody wants ────────────────────────────────────────────────────────────────────────────────────────

    /** A QoS 0 filter granted, the link lost, and while offline a QoS 1 reader asks for more and leaves with the first. */
    private suspend fun ClientRig<C>.raisedThenAllLeft(scope: CoroutineScope) {
        live()
        val first = subscribed(MqttSubscribe(TopicFilter.of(filter), QoS.AtMostOnce))
        link.lose()
        step()
        val raise = scope.launch { mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QoS.AtLeastOnce)) }
        step()
        raise.cancel()
        val left = scope.launchAnswer { first.unsubscribe() }
        step()
        left().fold({ it }, { error("refused: $it") })
        clock.advance(60_000_000_000)
        step()
    }

    @Test
    fun aRaiseDroppedOfflineLeavesTheFilterTheBrokerKeptToBeTakenBackOnceOnAResumedSession() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.raisedThenAllLeft(backgroundScope)
            r.reconnect(SessionPresent.Present)
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "no SUBSCRIBE at the higher QoS, one UNSUBSCRIBE for what the broker holds")
            r.feed(proto.unsubAck(r.listId(unsub)))
            r.assertGivenBack(books)
        }

    @Test
    fun aRaiseDroppedOfflineSendsNothingWhenTheBrokerLostTheSession() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            r.raisedThenAllLeft(backgroundScope)
            r.reconnect(SessionPresent.Absent)
            assertEquals(emptyList(), r.packets())
            r.assertGivenBack(books)
        }

    // ── live, then the link was lost ────────────────────────────────────────────────────────────────────────────────

    private suspend fun ClientRig<C>.liveThenLost(): MqttSubscription {
        live()
        val sub = subscribed(MqttSubscribe(TopicFilter.of(filter), QOS1))
        link.lose()
        step()
        return sub
    }

    @Test
    fun aSubscriptionLeftWhileOfflineIsTakenBackOnceWhenTheSessionResumes() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            val sub = r.liveThenLost()
            val left = backgroundScope.launchAnswer { sub.unsubscribe() }
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "the broker kept the session, so it holds the filter")
            r.feed(proto.unsubAck(r.listId(unsub)))
            left().fold({ it }, { error("refused: $it") })
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aSubscriptionWhoseLeaverIsCancelledWhileOfflineStillGetsItsOneUnsubscribeOnAResumedSession() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            val sub = r.liveThenLost()
            val job = backgroundScope.launch { sub.unsubscribe() }
            r.step()
            job.cancel()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2))
            r.feed(proto.unsubAck(r.listId(unsub)))
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
        }

    @Test
    fun aSubscriptionLeftWhileOfflineSendsNothingWhenTheBrokerLostTheSession() =
        runTest {
            val books = Books()
            val r = rig(this, books, onePlace())
            val sub = r.liveThenLost()
            val left = backgroundScope.launchAnswer { sub.unsubscribe() }
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            assertEquals(emptyList(), r.packets(), "neither an UNSUBSCRIBE nor a SUBSCRIBE again: the broker holds nothing")
            left().fold({ it }, { error("refused: $it") })
            r.assertPlaceFree(backgroundScope)
            r.assertGivenBack(books)
            // The filter is free to ask for again.
            val again = r.subscribeAsync(backgroundScope)
            val sent = r.packets().single()
            assertEquals("82", sent.substring(0, 2))
            r.feed(proto.subAck(r.listId(sent), QOS1))
            assertTrue(again.isCompleted)
        }

    @Test
    fun aSubscriptionLeftWhileOfflineForALostSessionLetsAWaitingReaderAskAgain() =
        runTest {
            val books = Books()
            val r = rig(this, books)
            val sub = r.liveThenLost()
            backgroundScope.launch { sub.unsubscribe() }
            r.step()
            var again: Result<*>? = null
            backgroundScope.launch { again = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of(filter), QOS1)) } }
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            val sent = r.packets().single()
            assertEquals("82", sent.substring(0, 2), "the reader that waited for the UNSUBSCRIBE asks, once it is moot")
            r.feed(proto.subAck(r.listId(sent), QOS1))
            assertTrue(again!!.isSuccess)
        }
}

class Mqtt311OfflineCancelTest : OfflineCancelTests<Unit>(V311)

class Mqtt5OfflineCancelTest : OfflineCancelTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
