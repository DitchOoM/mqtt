package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.Limits
import com.ditchoom.testkit.strictNoManagedCopies
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** One test per traced finding of the review of c8a0f5b (mqtt-review-c8a0f5b-2026-12-21.md), each red before its fix. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ReviewFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("rv/t")

    private fun hexOf(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun onePlace() = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))

    // ── 1: a cancelled publishTracked gave its op back twice ────────────────────────────────────────────────────────

    @Test
    fun aCancelledTrackedPublishGivesItsOpBackOnceSoTwoLaterOnesDoNotShareIt() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            r.mqtt.publishTracked(topic, payload("m1"), Confirmed.AtLeastOnce, Retain.NotRetained)
            r.step()
            val first = r.packets().single()
            val cancelled = launch { r.mqtt.publishTracked(topic, payload("m2"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            r.step()
            cancelled.cancel()
            r.step()
            r.feed(proto.ack(PacketType.PubAck, r.publishId(first, "rv/t"), 0))
            r.mqtt.publishTracked(topic, payload("mA"), Confirmed.AtLeastOnce, Retain.NotRetained)
            r.step()
            val a = r.packets().single()
            backgroundScope.launch { r.mqtt.publishTracked(topic, payload("BBBB"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            backgroundScope.launch { r.mqtt.publishTracked(topic, payload("CCCC"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            r.step()
            r.feed(proto.ack(PacketType.PubAck, r.publishId(a, "rv/t"), 0))
            r.step()
            val next = r.packets().single()
            assertTrue(next.contains(hexOf("BBBB")), "the next message is B, as it was published: $next")
        }

    // ── 10: queue memory is not kept by a publish made after the client ended ───────────────────────────────────────

    @Test
    fun aPublishMadeAfterTheClientEndedKeepsNoQueueMemory() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(proto, this, memory = audit.strictNoManagedCopies())
            r.live()
            r.mqtt.close()
            r.step()
            r.link.finish()
            r.step()
            assertEquals(0, audit.live, "everything is given back when the client ends")
            r.mqtt.publish(topic, payload("after the end"), Confirmed.AtLeastOnce)
            r.step()
            assertEquals(0, audit.live, "a publish that never got a place keeps no bytes: $audit")
        }

    // ── 11: a publisher already waiting for a place is refused when the link drops, as a new caller is ────────────

    @Test
    fun aPublisherWaitingForAPlaceIsRefusedWhenTheLinkDrops() =
        runTest {
            val r = ClientRig(proto, this, onePlace())
            r.live()
            r.mqtt.publishTracked(topic, payload("m1"), Confirmed.AtLeastOnce, Retain.NotRetained)
            r.step()
            val waiting = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("m2"), Confirmed.AtLeastOnce) }
            r.step()
            r.link.lose()
            r.step()
            val failure = waiting()
            assertTrue(
                failure is PublishResult.NotSent && failure.why is PublishQueueFull,
                "refused like a new caller while offline: $failure",
            )
        }

    // ── suspicion: a resend carries the same payload bytes as the first write ──────────────────────────────────────

    @Test
    fun aResendCarriesTheSamePayloadAsTheFirstWrite() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            backgroundScope.launch { r.mqtt.publishTracked(topic, payload("payload-bytes-xyz"), Confirmed.AtLeastOnce, Retain.NotRetained) }
            r.step()
            val first = r.packets().single()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(com.ditchoom.mqtt.SessionPresent.Present)
            val again = r.packets().single()
            assertEquals(first.substring(2), again.substring(2), "same bytes after the fixed header's first byte")
            assertEquals(first.substring(0, 2).toInt(16) or 0x08, again.substring(0, 2).toInt(16), "only the DUP flag differs")
        }

    // ── suspicion: a handle taken back keeps that failure when the session ends ───────────────────────────────────

    @Test
    fun aHandleTakenBackKeepsItsReasonWhenTheSessionEnds() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            val handle = r.mqtt.publishTracked(topic, payload("one"), Confirmed.AtLeastOnce, Retain.NotRetained)
            assertEquals(Retraction.TakenBack, handle.takeBack())
            r.mqtt.close()
            r.step()
            val failed = assertIs<PublishState.Ended.Failed>(handle.state.value)
            assertSame(
                PublishTakenBack,
                assertIs<PublishResult.NotSent>(failed.result).why,
                "still the take back, not how the session ended",
            )
        }
}

class Mqtt311ReviewFindingsTest : ReviewFindingsTests<Unit>(V311)

class Mqtt5ReviewFindingsTest : ReviewFindingsTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
