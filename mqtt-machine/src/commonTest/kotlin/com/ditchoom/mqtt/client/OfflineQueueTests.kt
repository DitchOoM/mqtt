package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a publish does while the client is offline, on virtual time, for 3.1.1 and 5.0 (owner decisions 2026-12-21):
 * a QoS 1/2 message is the queue's from the moment publish returns or suspends (its caller may reuse or free the buffer
 * at once), is sent when the client is online again and is not lost when its caller leaves; QoS 0 is never queued.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class OfflineQueueTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("offline/queue")

    private fun rig(
        scope: TestScope,
        settings: MqttSettings = MqttSettings.Default,
    ) = ClientRig(proto, scope, settings)

    /** A buffer the caller owns and will overwrite: [text] to read. */
    private fun callers(text: String): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate((text.length + 16).bytes)
        buffer.fill(text)
        return buffer
    }

    /** The caller reuses its buffer for something else. */
    private fun PlatformBuffer.overwrite(text: String) = fill(text)

    private fun PlatformBuffer.fill(text: String) {
        resetForWrite()
        val raw = text.encodeToByteArray()
        writeBytes(raw, 0, raw.size)
        resetForRead()
    }

    private fun hexOf(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    // ── the queue owns its bytes ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aQueuedPublishIsNotChangedByItsCallerReusingTheBuffer() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            r.mqtt.publishTracked(topic, mine, QOS1, Retain.NotRetained)
            mine.overwrite("XXXXXXXXXXX")
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("the-message")), "the message as it was published: $sent")
        }

    @Test
    fun aQueuedPublishWhoseCallerLeftIsNotChangedByItsCallerReusingTheBuffer() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            val job = backgroundScope.launch { r.mqtt.publish(topic, mine, QOS1) }
            r.step()
            job.cancel()
            r.step()
            mine.overwrite("XXXXXXXXXXX")
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("the-message")), "the message as it was published: $sent")
            r.feed(proto.ack(com.ditchoom.mqtt.PacketType.PubAck, r.publishId(sent, "offline/queue"), 0))
            assertEquals(0, r.mqtt.core.unsettled(), "its place went back")
        }

    @Test
    fun aQueuedQoS2PublishIsSentWhenTheClientIsOnlineAgainAlthoughItsCallerLeft() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            val job = backgroundScope.launch { r.mqtt.publish(topic, mine, QoS.ExactlyOnce) }
            r.step()
            job.cancel()
            r.step()
            r.reconnect()
            val sent = r.packets().single()
            assertEquals("34", sent.substring(0, 2), "a QoS 2 PUBLISH")
        }

    // ── QoS 0 is never queued: what "offline" means ─────────────────────────────────────────────────────────────────

    /** "Offline" is every moment no link is Live: a link is Live from the CONNACK that accepted it until it begins to end. */
    private fun <T> CallResult<T>.failure(): Failure = fold({ fail("expected a failure, got $it") }, { it })

    private suspend fun ClientRig<C>.qos0(): CallResult<Published> =
        mqtt.publish(topic, callers("zero"), QoS.AtMostOnce, Retain.NotRetained, PublishState.Written)

    private fun assertNotSentOffline(result: CallResult<Published>) {
        val failure = assertIs<PublishNotSent>(result.failure())
        assertSame(OfflineNow, failure.why)
    }

    @Test
    fun aQoS0PublishBeforeTheFirstConnAckFailsAtOnceAndIsNeverSentLater() =
        runTest {
            val r = rig(this)
            r.start()
            assertNotSentOffline(r.qos0())
            val handle = r.mqtt.publishTracked(topic, callers("zero"), QoS.AtMostOnce, Retain.NotRetained)
            assertIs<PublishState.Failed>(handle.state.value)
            r.reconnect()
            assertEquals(emptyList(), r.packets(), "never queued, so nothing is sent when the link comes")
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    @Test
    fun aQoS0PublishWhileConnectIsOutAndNotAnsweredFailsAtOnce() =
        runTest {
            val r = rig(this)
            r.start()
            r.dial()
            assertNotSentOffline(r.qos0())
            r.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun aQoS0PublishBetweenLinksFailsAtOnce() =
        runTest {
            val r = rig(this)
            r.live()
            r.link.lose()
            r.step()
            assertNotSentOffline(r.qos0())
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect()
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun aQoS0PublishWhileTheLinkIsBeingReplacedFailsAtOnceAndOneOnTheNewLinkIsSent() =
        runTest {
            val r = rig(this)
            r.live()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.dial()
            assertNotSentOffline(r.qos0())
            r.feed(proto.connAck(SessionPresent.Absent, 0xFFFF))
            r.qos0().fold({ assertSame(PublishState.Written, it.milestone) }, { fail("online now: $it") })
            assertEquals("30", r.packets().single().substring(0, 2))
        }

    @Test
    fun aQoS0PublishWhileALinkIsLiveIsWritten() =
        runTest {
            val r = rig(this)
            r.live()
            r.qos0().fold({ assertSame(PublishState.Written, it.milestone) }, { fail("online: $it") })
            assertEquals("30", r.packets().single().substring(0, 2))
        }

    @Test
    fun aQoS0PublishPlacedWhileLiveButTakenInByTheLaneAfterTheLinkWentIsNotQueuedEither() =
        runTest {
            val r = rig(this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, callers("zero"), QoS.AtMostOnce, Retain.NotRetained)
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect()
            // Written before the link went, or settled as never sent: never queued for the next link.
            val state = handle.state.value
            val written = r.packets().isNotEmpty()
            assertTrue(
                state is PublishState.Written && !written || state is PublishState.Failed && !written,
                "state $state, written again: $written",
            )
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aQoS1PublishAmongQoS0sIsTheOnlyOneQueued() =
        runTest {
            val r = rig(this)
            r.start()
            assertNotSentOffline(r.qos0())
            r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            assertNotSentOffline(r.qos0())
            r.reconnect()
            assertEquals("32", r.packets().single().substring(0, 2))
        }

    @Test
    fun aQoS1PublishBetweenLinksWhoseCallerLeftIsSentOnTheNextLink() =
        runTest {
            val r = rig(this)
            r.live()
            r.link.lose()
            r.step()
            val mine = callers("the-message")
            val job = backgroundScope.launch { r.mqtt.publish(topic, mine, QOS1) }
            r.step()
            job.cancel()
            r.step()
            mine.overwrite("XXXXXXXXXXX")
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("the-message")), sent)
            r.feed(proto.ack(PacketType.PubAck, r.publishId(sent, "offline/queue"), 0))
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    // ── not sent, or sent without an acknowledgement ────────────────────────────────────────────────────────────────

    private val retryNever =
        MqttSettings.Default.withReconnect(
            com.ditchoom.sansio.Reconnect
                .with { _, _, _ -> com.ditchoom.sansio.ReconnectDecision.GiveUp },
        )

    @Test
    fun aPublishNeverWrittenWhenTheSessionEndsIsNotSent() =
        runTest {
            val r = rig(this, retryNever)
            r.start()
            val handle = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            r.dial().lose()
            r.step()
            val failed = assertIs<PublishState.Failed>(handle.state.value)
            assertIs<PublishNotSent>(failed.failure)
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    @Test
    fun aPublishWrittenToALinkThatIsGoneWhoseSessionWasLostIsSentWithoutAnAcknowledgement() =
        runTest {
            val r = rig(this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            r.step()
            assertSame(PublishState.Written, handle.state.value)
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            val failed = assertIs<PublishState.Failed>(handle.state.value)
            assertSame(SessionDiscarded, assertIs<PublishSentNoAck>(failed.failure).why)
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    // ── the queue is limited by messages and by bytes ───────────────────────────────────────────────────────────────

    private fun bytesLimited(bytes: Long) = MqttSettings.Default.withLimits(Limits.Default.withMaxQueuedSendBytes(bytes.bytes))

    @Test
    fun aPublishPastTheQueuesBytesIsRefusedAtOnceSayingWhichLimitItsValueAndWhatWasAsked() =
        runTest {
            val r = rig(this, bytesLimited(100))
            r.start()
            r.mqtt.publishTracked(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained)
            r.mqtt.publishTracked(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained)
            val held = r.mqtt.core.queuedBytes()
            val refused = r.mqtt.publish(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained, PublishState.Queued)
            val full = assertIs<PublishQueueFull>(assertIs<PublishNotSent>(refused.failure()).why)
            assertEquals(Limit.QueuedSendBytes, full.limit)
            assertEquals(100L, full.allowed)
            assertEquals(held, full.held)
            assertEquals(held / 2, full.asked, "what this publish asked: its packet's bytes")
            assertEquals(held, r.mqtt.core.queuedBytes(), "the refused one is not counted")
            assertEquals(2, r.mqtt.core.unsettled(), "and holds no place")
        }

    @Test
    fun aSingleMessageLargerThanTheWholeQueueIsRefusedWithNothingHeld() =
        runTest {
            val r = rig(this, bytesLimited(30))
            r.start()
            val refused =
                r.mqtt.publish(
                    topic,
                    callers("a-payload-that-cannot-fit-in-thirty"),
                    QOS1,
                    Retain.NotRetained,
                    PublishState.Queued,
                )
            val full = assertIs<PublishQueueFull>(assertIs<PublishNotSent>(refused.failure()).why)
            assertEquals(0L, full.held)
            assertEquals(30L, full.allowed)
            assertTrue(full.asked > 30)
        }

    @Test
    fun theQueuesBytesAreGivenBackWhenMessagesAreAcknowledged() =
        runTest {
            val r = rig(this, bytesLimited(100))
            r.start()
            r.mqtt.publishTracked(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained)
            r.mqtt.publishTracked(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained)
            r.reconnect()
            val sent = r.packets()
            assertEquals(2, sent.size)
            // Written, not acknowledged: still counted, because a resend needs them.
            assertTrue(r.mqtt.core.queuedBytes() > 0)
            for (p in sent) r.feed(proto.ack(PacketType.PubAck, r.publishId(p, "offline/queue"), 0))
            assertEquals(0, r.mqtt.core.queuedBytes())
            val again = r.mqtt.publish(topic, callers("twenty-bytes-of-text"), QOS1, Retain.NotRetained, PublishState.Queued)
            again.fold({ }, { fail("room again: $it") })
        }

    @Test
    fun whileNoLinkIsUpAFullSessionRefusesTheMessageAtOnceAndWhileOneIsUpItWaitsForAPlace() =
        runTest {
            val one = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))
            val r = rig(this, one)
            r.start()
            r.mqtt.publishTracked(topic, callers("first"), QOS1, Retain.NotRetained)
            val refused = r.mqtt.publish(topic, callers("second"), QOS1, Retain.NotRetained, PublishState.Queued)
            val full = assertIs<PublishQueueFull>(assertIs<PublishNotSent>(refused.failure()).why)
            assertEquals(Limit.InFlightOps, full.limit)
            assertEquals(1L, full.allowed)
            assertEquals(1L, full.held)
            assertEquals(1L, full.asked)
            r.reconnect()
            val first = r.packets().single()
            // A link is up now: the next one waits for the place instead.
            var done = false
            backgroundScope.launch {
                r.mqtt.publish(topic, callers("third"), QOS1, Retain.NotRetained, PublishState.Queued)
                done = true
            }
            r.step()
            assertEquals(false, done, "online, a full session makes the caller wait")
            r.feed(proto.ack(PacketType.PubAck, r.publishId(first, "offline/queue"), 0))
            assertTrue(done, "its place came free")
        }

    // ── taking a queued message back ────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMessageTakenBackWhileOfflineIsNeverWrittenAndGivesItsPlaceAndBytesBack() =
        runTest {
            val one = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))
            val r = rig(this, one)
            r.start()
            val handle = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            assertTrue(r.mqtt.core.queuedBytes() > 0)
            assertEquals(Retraction.TakenBack, handle.takeBack())
            assertEquals(0, r.mqtt.core.queuedBytes(), "its bytes are free at once, for the next message")
            val failed = assertIs<PublishState.Failed>(handle.state.value)
            assertSame(PublishTakenBack, assertIs<PublishNotSent>(failed.failure).why)
            r.reconnect()
            assertEquals(emptyList(), r.packets(), "nothing of it was written")
            assertEquals(0, r.mqtt.core.unsettled(), "its place went back once the session reached it")
            r.mqtt.publish(topic, callers("two"), QOS1, Retain.NotRetained, PublishState.Queued).fold({ }, { fail("a place: $it") })
        }

    @Test
    fun aMessageTheSessionAlreadyWroteCannotBeTakenBack() =
        runTest {
            val r = rig(this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            r.step()
            assertSame(PublishState.Written, handle.state.value)
            assertEquals(Retraction.TooLate, handle.takeBack())
            r.feed(proto.ack(PacketType.PubAck, r.publishId(r.packets().single(), "offline/queue"), 0))
            assertSame(PublishState.Acked, handle.state.value)
        }

    @Test
    fun aMessageIsTakenBackAtMostOnce() =
        runTest {
            val r = rig(this)
            r.start()
            val handle = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            assertEquals(Retraction.TakenBack, handle.takeBack())
            assertEquals(Retraction.TooLate, handle.takeBack())
            r.reconnect()
            assertEquals(0, r.mqtt.core.queuedBytes(), "its bytes were given back once")
        }

    @Test
    fun aHandleOfAnEarlierMessageCannotTakeBackALaterOneThatReusedItsPooledOp() =
        runTest {
            val r = rig(this)
            r.live()
            val first = r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            r.step()
            r.feed(proto.ack(PacketType.PubAck, r.publishId(r.packets().single(), "offline/queue"), 0))
            assertSame(PublishState.Acked, first.state.value)
            r.link.lose()
            r.step()
            val second = r.mqtt.publishTracked(topic, callers("two"), QOS1, Retain.NotRetained)
            assertEquals(Retraction.TooLate, first.takeBack(), "that message is over")
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertEquals("32", r.packets().single().substring(0, 2), "the later message was not taken back")
            assertSame(PublishState.Written, second.state.value)
        }

    // ── the queue's memory ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPublishWrittenStraightIntoTheQueuesMemoryIsSentAsWritten() =
        runTest {
            val r = rig(this)
            r.start()
            val job =
                backgroundScope.launch {
                    r.mqtt.publishWriting(topic, QOS1, Retain.NotRetained, PublishState.Acked, 32) { out ->
                        val raw = "written-in-place".encodeToByteArray()
                        out.writeBytes(raw, 0, raw.size)
                    }
                }
            r.step()
            job.cancel()
            r.step()
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("written-in-place")), sent)
            assertEquals("32", sent.substring(0, 2))
        }

    @Test
    fun aPublishWrittenIntoTheQueuesMemoryMakesNoBufferOfItsOwnBeyondTheQueuesOne() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(proto, this, MqttSettings.Default, memory = audit)
            r.live()
            val made = audit.made
            r.mqtt.publishWriting(topic, QoS.AtMostOnce, Retain.NotRetained, PublishState.Written, 32) { out ->
                val raw = "in-place".encodeToByteArray()
                out.writeBytes(raw, 0, raw.size)
            }
            assertEquals(made + 1, audit.made, "one buffer: the queue's, written into directly")
            r.mqtt.publishWriting(topic, QoS.AtMostOnce, Retain.NotRetained, PublishState.Written, 32) { out ->
                val raw = "in-place".encodeToByteArray()
                out.writeBytes(raw, 0, raw.size)
            }
            assertEquals(made + 1, audit.made, "and it is reused")
            assertTrue(r.packets().all { it.contains(hexOf("in-place")) })
        }

    @Test
    fun theQueuesMemoryIsGivenBackWhenTheClientEnds() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(proto, this, retryNever, memory = audit)
            r.start()
            r.mqtt.publishTracked(topic, callers("one"), QOS1, Retain.NotRetained)
            r.dial().lose()
            r.step()
            assertEquals(0, audit.live(256), "the queue's bytes went back with the client")
        }
}

class Mqtt311OfflineQueueTest : OfflineQueueTests<Unit>(V311)

class Mqtt5OfflineQueueTest : OfflineQueueTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
