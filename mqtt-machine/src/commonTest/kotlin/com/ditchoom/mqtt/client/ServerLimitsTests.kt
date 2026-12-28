@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.v5.Availability
import com.ditchoom.mqtt.v5.MaximumPacketSize
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.ServerKeepAlive
import com.ditchoom.mqtt.v5.TopicAlias
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.TopicAliasMaximum
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a 5.0 server's CONNACK limits the client to (§3.2.2.3), and that the client obeys it with nothing written for a call
 * over a limit: Maximum QoS, Retain Available, Maximum Packet Size, Topic Alias Maximum, Wildcard and Shared Subscription
 * Available, Server Keep Alive, Receive Maximum; and what holds for calls queued before the limits were known, and for a
 * session resumed on a link whose server limits differently. Virtual time, the test playing the broker.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerLimitsTests {
    private val none = ConnAckProperties.None

    private fun connAck(
        properties: ConnAckProperties,
        present: SessionPresent = SessionPresent.Absent,
    ): ReadBuffer = bytes { Mqtt5ConnAck(present, ReasonCode.Success, properties).encodeInto(it) }

    private fun TestScope.rig(properties: ConnAckProperties = none): ClientRig<com.ditchoom.mqtt.v5.DisconnectReason> {
        val r = ClientRig(V5, this)
        r.live(connAck = connAck(properties))
        return r
    }

    private val topic = TopicName.of("t/a")

    private fun <T> CallResult<T>.failure(): Failure = fold({ fail("expected a refusal, got $it") }, { it })

    private fun PublishResult.failure(): Failure =
        when (this) {
            is PublishResult.NotSent -> why
            is PublishResult.SentNoAck -> why
            else -> fail("expected a refusal, got $this")
        }

    private fun Qos0PublishResult.failure(): Failure =
        when (this) {
            is Qos0PublishResult.NotSent -> why
            Qos0PublishResult.Sent -> fail("expected a refusal, got $this")
        }

    private fun hasType(
        packet: String,
        type: PacketType,
    ) = assertEquals(type.nibble, packet.substring(0, 1).toInt(16), "packet $packet")

    // ── Maximum QoS (§3.2.2.3.4, MQTT-3.2.2-11) ─────────────────────────────────────────────────────────────────────

    @Test
    fun aQos2PublishIsRefusedWhenTheServerTakesQos1AtMostAndNothingIsWritten() =
        runTest {
            val r = rig(none.withMaximumQoS(QoS.AtLeastOnce))
            val answer = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("two"), Confirmed.ExactlyOnce) }
            r.step()
            val refused = assertIs<QosAboveServerMaximum>(answer().failure())
            assertEquals(QoS.ExactlyOnce, refused.requested)
            assertEquals(QoS.AtLeastOnce, refused.maximum)
            assertEquals(emptyList(), r.packets(), "a PUBLISH the server cannot take is never written")
            backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("one"), Confirmed.AtLeastOnce) }
            r.step()
            hasType(r.packets().single(), PacketType.Publish)
        }

    @Test
    fun aServerThatTakesQos0OnlyRefusesQos1AndQos2ButTakesQos0() =
        runTest {
            val r = rig(none.withMaximumQoS(QoS.AtMostOnce))
            val one = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("one"), Confirmed.AtLeastOnce) }
            val two = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("two"), Confirmed.ExactlyOnce) }
            r.step()
            assertEquals(QoS.AtMostOnce, assertIs<QosAboveServerMaximum>(one().failure()).maximum)
            assertIs<QosAboveServerMaximum>(two().failure())
            assertEquals(emptyList(), r.packets())
            val zero = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, payload("zero")) }
            r.step()
            assertSame(Qos0PublishResult.Sent, zero())
            hasType(r.packets().single(), PacketType.Publish)
        }

    // ── Retain Available (§3.2.2.3.5, MQTT-3.2.2-14) ────────────────────────────────────────────────────────────────

    @Test
    fun aRetainedPublishIsRefusedWhenTheServerKeepsNoRetainedMessagesAndTheFlagIsNeverDropped() =
        runTest {
            val r = rig(none.withRetainAvailable(Availability.NotAvailable))
            val retained =
                backgroundScope.launchAnswer {
                    r.mqtt.publishAtMostOnce(topic, payload("kept"), Retain.Retained)
                }
            r.step()
            assertSame(RetainNotAvailable, retained().failure())
            assertEquals(emptyList(), r.packets(), "not sent as a plain message either")
            val plain = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, payload("plain")) }
            r.step()
            assertSame(Qos0PublishResult.Sent, plain())
            hasType(r.packets().single(), PacketType.Publish)
        }

    // ── Maximum Packet Size (§3.2.2.3.6, MQTT-3.2.2-15) ─────────────────────────────────────────────────────────────

    private fun TestScope.sizeOfAPublish(text: String = "some payload"): Int {
        val r = rig()
        val sent = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, payload(text)) }
        r.step()
        sent()
        return r.packets().single().length / 2
    }

    @Test
    fun aPublishPastTheServersMaximumPacketSizeIsRefusedAndOneAtItIsSent() =
        runTest {
            val size = sizeOfAPublish()
            val fits = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(size.toLong())))
            val atLimit = backgroundScope.launchAnswer { fits.mqtt.publishAtMostOnce(topic, payload("some payload")) }
            fits.step()
            assertSame(Qos0PublishResult.Sent, atLimit())
            assertEquals(size, fits.packets().single().length / 2)

            val over = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(size - 1L)))
            val refused = backgroundScope.launchAnswer { over.mqtt.publishAtMostOnce(topic, payload("some payload")) }
            over.step()
            val failure = assertIs<PacketAboveServerMaximum>(refused().failure())
            assertEquals(size, failure.size)
            assertEquals(size - 1L, failure.maximum)
            assertEquals(emptyList(), over.packets())
        }

    @Test
    fun thePayloadRoomOfARefusedPublishIsExactlyWhatFitsAcrossTheRemainingLengthBorder() =
        runTest {
            val fixed = sizeOfAPublish("") - 2L
            for (maximum in longArrayOf(129, 130, 131, 133)) {
                val big = "x".repeat(400)
                val over = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(maximum)))
                val refused = backgroundScope.launchAnswer { over.mqtt.publishAtMostOnce(topic, payload(big)) }
                over.step()
                val room = assertIs<PacketAboveServerMaximum>(refused().failure()).payloadRoom
                val remaining =
                    when {
                        maximum - 2 <= 127 -> maximum - 2
                        maximum - 3 >= 128 -> maximum - 3
                        else -> 127L
                    }
                assertEquals(remaining - fixed, room.toLong(), "maximum $maximum")
                val fits = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(maximum)))
                val sent = backgroundScope.launchAnswer { fits.mqtt.publishAtMostOnce(topic, payload("x".repeat(room))) }
                fits.step()
                assertSame(Qos0PublishResult.Sent, sent())
                assertTrue(fits.packets().single().length / 2 <= maximum)
                val one = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(maximum)))
                val tooMuch = backgroundScope.launchAnswer { one.mqtt.publishAtMostOnce(topic, payload("x".repeat(room + 1))) }
                one.step()
                assertIs<PacketAboveServerMaximum>(tooMuch().failure())
            }
        }

    @Test
    fun aSubscribePastTheServersMaximumPacketSizeIsRefusedAndNothingIsWritten() =
        runTest {
            val r = rig(none.withMaximumPacketSize(MaximumPacketSize.bytes(8)))
            val answer = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/long/enough/filter"), QOS1)) }
            r.step()
            assertIs<PacketAboveServerMaximum>(answer().failure())
            assertEquals(emptyList(), r.packets())
        }

    // ── Topic Alias Maximum (§3.2.2.3.8, MQTT-3.2.2-17, MQTT-3.2.2-18) ──────────────────────────────────────────────

    private suspend fun ClientRig<*>.aliased(alias: Int): Qos0PublishResult =
        (mqtt as Mqtt5).publishAtMostOnce(
            topic,
            payload("x"),
            Retain.NotRetained,
            PublishProperties.None.withTopicAlias(TopicAlias.of(alias)),
        )

    @Test
    fun aTopicAliasIsRefusedWhenTheServerTakesNoneOrOnlyLowerOnes() =
        runTest {
            val none0 = rig()
            val absent = backgroundScope.launchAnswer { none0.aliased(1) }
            none0.step()
            val refused = assertIs<TopicAliasAboveServerMaximum>(absent().failure())
            assertEquals(1, refused.alias)
            assertEquals(0, refused.maximum)
            assertEquals(emptyList(), none0.packets())

            val five = rig(none.withTopicAliasMaximum(TopicAliasMaximum(5)))
            val six = backgroundScope.launchAnswer { five.aliased(6) }
            five.step()
            assertEquals(5, assertIs<TopicAliasAboveServerMaximum>(six().failure()).maximum)
            assertEquals(emptyList(), five.packets())
            val fine = backgroundScope.launchAnswer { five.aliased(5) }
            five.step()
            assertSame(Qos0PublishResult.Sent, fine())
            hasType(five.packets().single(), PacketType.Publish)
        }

    // ── Wildcard and Shared Subscription Available (§3.2.2.3.11, §3.2.2.3.13) ───────────────────────────────────────

    @Test
    fun aWildcardFilterIsRefusedWhenTheServerTakesNoneAndAnExactOneIsSent() =
        runTest {
            val r = rig(none.withWildcardSubscriptions(Availability.NotAvailable))
            val wildcard = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/+"), QOS1)) }
            val deep = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/#"), QOS1)) }
            r.step()
            assertSame(WildcardsNotAvailable, wildcard().failure())
            assertSame(WildcardsNotAvailable, deep().failure())
            assertEquals(emptyList(), r.packets())
            r.subscribed(MqttSubscribe(TopicFilter.of("a/b"), QOS1))
        }

    @Test
    fun aSharedFilterIsRefusedWhenTheServerTakesNone() =
        runTest {
            val r = rig(none.withSharedSubscriptions(Availability.NotAvailable))
            val shared = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("\$share/g/a/b"), QOS1)) }
            r.step()
            assertSame(SharedSubscriptionsNotAvailable, shared().failure())
            assertEquals(emptyList(), r.packets())
            r.subscribed(MqttSubscribe(TopicFilter.of("a/b"), QOS1))
        }

    @Test
    fun aSharedWildcardFilterNamesTheWildcardWhenBothAreUnavailable() =
        runTest {
            val r =
                rig(
                    none
                        .withWildcardSubscriptions(Availability.NotAvailable)
                        .withSharedSubscriptions(Availability.NotAvailable),
                )
            val both = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("\$share/g/a/+"), QOS1)) }
            r.step()
            assertSame(WildcardsNotAvailable, both().failure())
            assertEquals(emptyList(), r.packets())
        }

    // ── Server Keep Alive (§3.2.2.3.14, MQTT-3.2.2-21) ──────────────────────────────────────────────────────────────

    @Test
    fun theServersKeepAliveReplacesOursAndSetsWhenTheClientPings() =
        runTest {
            val r = rig(none.withServerKeepAlive(ServerKeepAlive.of(KeepAlive.seconds(10))))
            r.link.advance(9_000_000_000)
            assertEquals(emptyList(), r.packets())
            r.link.advance(1_000_000_000)
            assertEquals(listOf(V5.pingReq().hex()), r.packets(), "we asked for no keep alive; the server's 10 s rules")
        }

    // ── Receive Maximum (§3.2.2.3.3, MQTT-4.9.0-2) ──────────────────────────────────────────────────────────────────

    @Test
    fun aResumedSessionResendsNoMoreThanTheNewLinksReceiveMaximumUntilTheServerAnswers() =
        runTest {
            val r = rig()
            val writes =
                (1..3).map {
                    backgroundScope.launchAnswer {
                        r.mqtt.core.publish(
                            topic,
                            payload("m$it"),
                            QoS.AtLeastOnce,
                            Retain.NotRetained,
                            Until.Written,
                        )
                    }
                }
            r.step()
            val first = r.packets()
            assertEquals(3, first.size)
            writes.forEach { it() }
            val ids = first.map { r.publishId(it, "t/a") }
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present, connAck(none.withReceiveMaximum(ReceiveMaximum.of(2)), SessionPresent.Present))
            val resent = r.packets()
            assertEquals(2, resent.size, "the server holds two at once: the third waits for an answer")
            assertEquals(ids.take(2), resent.map { r.publishId(it, "t/a") })
            r.feed(V5.ack(PacketType.PubAck, ids[0], 0))
            val third = r.packets()
            assertEquals(1, third.size)
            assertEquals(ids[2], r.publishId(third.single(), "t/a"))
        }

    // ── calls queued before the limits are known, and limits that change with the link ─────────────────────────────────

    @Test
    fun callsQueuedOfflineAreCheckedAgainstTheLinkTheyAreWrittenOn() =
        runTest {
            val r = ClientRig(V5, this)
            val q2 =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("two"),
                        Confirmed.ExactlyOnce,
                        Retain.NotRetained,
                    )
                }
            val q1 =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("one"),
                        Confirmed.AtLeastOnce,
                        Retain.NotRetained,
                    )
                }
            r.step()
            assertSame(PublishState.Open.Queued, q2().state.value, "nothing is known of the server yet: queued, not refused")
            r.live(connAck = connAck(none.withMaximumQoS(QoS.AtLeastOnce)))
            val refused = assertIs<PublishState.Ended.Failed>(q2().state.value)
            assertIs<QosAboveServerMaximum>(assertIs<PublishResult.NotSent>(refused.result).why)
            assertSame(PublishState.Open.Written, q1().state.value, "the call behind it is not held up by it")
            hasType(r.packets().single(), PacketType.Publish)
        }

    @Test
    fun aWildcardSubscribeQueuedOfflineIsRefusedByTheLinkItIsWrittenOn() =
        runTest {
            val r = ClientRig(V5, this)
            val answer = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/#"), QOS1)) }
            r.step()
            r.live(connAck = connAck(none.withWildcardSubscriptions(Availability.NotAvailable)))
            assertSame(WildcardsNotAvailable, answer().failure())
            assertEquals(emptyList(), r.packets())
        }

    @Test
    fun theLimitsOfALinkThatEndedDoNotRefuseACallMadeBeforeTheNextLink() =
        runTest {
            val r = rig(none.withMaximumQoS(QoS.AtLeastOnce))
            r.link.lose()
            r.step()
            val handle =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("two"),
                        Confirmed.ExactlyOnce,
                        Retain.NotRetained,
                    )
                }
            r.step()
            assertSame(PublishState.Open.Queued, handle().state.value, "the next server may take it")
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent, connAck(none))
            assertSame(PublishState.Open.Written, handle().state.value)
            hasType(r.packets().single(), PacketType.Publish)
        }

    @Test
    fun aQos2PublishWrittenBeforeTheLinkDiedIsNotSentAgainToAServerThatTakesQos1AtMost() =
        runTest {
            val r = rig()
            val handle =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("two"),
                        Confirmed.ExactlyOnce,
                        Retain.NotRetained,
                    )
                }
            r.step()
            hasType(r.packets().single(), PacketType.Publish)
            assertSame(PublishState.Open.Written, handle().state.value)
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present, connAck(none.withMaximumQoS(QoS.AtLeastOnce), SessionPresent.Present))
            val failed = assertIs<PublishState.Ended.Failed>(handle().state.value)
            // Written on the earlier link: it may have arrived, so it is "sent, no acknowledgement".
            val unavailable = assertIs<PublishNotResent>(assertIs<PublishResult.SentNoAck>(failed.result).why)
            assertEquals(QoS.AtLeastOnce, assertIs<QosAboveServerMaximum>(unavailable.because).maximum)
            assertEquals(emptyList(), r.packets(), "its resend would break MQTT-3.2.2-11")
        }

    @Test
    fun aQos2ExchangeThatReachedPubRelIsFinishedOnALinkThatTakesQos1AtMost() =
        runTest {
            val r = rig()
            val handle =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("two"),
                        Confirmed.ExactlyOnce,
                        Retain.NotRetained,
                    )
                }
            r.step()
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(V5.ack(PacketType.PubRec, id, 0))
            assertIs<PublishState.Open.Acked>(handle().state.value)
            r.packets()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present, connAck(none.withMaximumQoS(QoS.AtLeastOnce), SessionPresent.Present))
            assertEquals(listOf(r.ack(PacketType.PubRel, id)), r.packets(), "a PUBREL is not a PUBLISH: the exchange completes")
            r.feed(V5.ack(PacketType.PubComp, id, 0))
            assertIs<PublishState.Ended.Completed>(handle().state.value)
        }
}
