package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.client.RequestRig.Companion.fromHex
import com.ditchoom.mqtt.client.RequestRig.Companion.publishWith
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.PayloadFormat
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.SubscriptionIdentifier
import com.ditchoom.mqtt.v5.SubscriptionIdentifiers
import com.ditchoom.mqtt.v5.UserProperties
import com.ditchoom.mqtt.v5.properties5
import com.ditchoom.mqtt.wire.Mqtt5Frames
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import com.ditchoom.mqtt.wire.PublishProperties as WireProperties

/** What a handler sees of a 5.0 message's properties (§3.3.2.3), and the answering side of request and response (§4.10). */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5RespondTests {
    private val request =
        WireProperties.None
            .withResponseTopic(TextProperty.Present("asker/replies"))
            .withCorrelationData(BinaryProperty.Present(fromHex("0102ff")))

    /** A 5.0 client reading `q/t`, and what its handler made of each message. */
    private class Reader<T>(
        val r: RequestRig,
        val seen: List<T>,
    )

    private suspend fun <T> reader(
        scope: TestScope,
        settings: MqttSettings = MqttSettings.Default,
        look: (Mqtt5<*>, MqttMessage) -> T,
    ): Reader<T> {
        val r = RequestRig(scope, settings)
        r.rig.live()
        val seen = ArrayList<T>()
        val subscription = r.rig.subscribed(MqttSubscribe(TopicFilter.of("q/t"), ClientRig.QOS1))
        scope.backgroundScope.launch { subscription.readEach { seen += look(r.mqtt, it) } }
        r.rig.step()
        return Reader(r, seen)
    }

    private fun Reader<*>.receive(
        properties: WireProperties,
        delivery: Delivery = Delivery.AtMostOnce,
    ) = r.rig.feed(publishWith(delivery, "q/t", "question", properties))

    private suspend fun answerable(
        scope: TestScope,
        settings: MqttSettings = MqttSettings.Default,
    ): Pair<RequestRig, ReceivedRequest.Answerable> {
        val reader = reader(scope, settings) { mqtt, message -> mqtt.requestOf(message) }
        reader.receive(request)
        return reader.r to assertIs<ReceivedRequest.Answerable>(reader.seen.single())
    }

    private class Written(
        val topic: String,
        val payload: String,
        val correlation: BinaryProperty,
        val id: Int,
    )

    private fun written(packet: String): Written {
        val input = fromHex(packet)
        val head = Mqtt5Publish.head(input, Mqtt5Frames.peek(input, Int.MAX_VALUE).fold({ it }, { error("not whole") }))
        return Written(
            head.topic(input),
            head.withPayload(input) { RequestRig.text(it) },
            head.properties(input).correlationData,
            head.delivery.fold({ 0 }, { id, _ -> id.value }),
        )
    }

    // ── properties ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aHandlerSeesEveryPropertyThePublisherSet_3_3_2_3() =
        runTest {
            var copied: List<PublishProperties> = emptyList()
            for (delivery in listOf(Delivery.AtMostOnce, ClientRig.q1(9))) {
                val reader =
                    reader(this) { _, m ->
                        val p = m.properties5
                        copied = copied + p.copied()
                        listOf(
                            p.payloadFormat,
                            p.messageExpiry,
                            (p.contentType as TextProperty.Present).text,
                            (p.responseTopic as TextProperty.Present).text,
                            p.correlationData({ "none" }, { it.hex() }),
                            p.userProperties,
                            RequestRig.text(m.payload),
                            m.topic.toString(),
                        ).toString()
                    }
                reader.receive(
                    request
                        .withPayloadFormat(PayloadFormat.Utf8)
                        .withMessageExpiry(Interval.seconds(0xFEDC_BA98))
                        .withContentType(TextProperty.Present("text/plain"))
                        .withUserProperties(UserProperties.of("a", "1").plus("a", "2"))
                        .withSubscriptionIdentifiers(SubscriptionIdentifiers.Empty.plus(SubscriptionIdentifier.of(1))),
                    delivery,
                )
                assertEquals(
                    "[Utf8, Interval(4275878552s), text/plain, asker/replies, 0102ff, UserProperties(a=1, a=2), question, q/t]",
                    reader.seen.single(),
                )
            }
            // The copies outlive the handler and the buffers the messages were read from.
            for (c in copied) {
                assertEquals("0102ff", (c.correlationData as BinaryProperty.Present).bytes.hex())
                assertEquals("asker/replies", (c.responseTopic as TextProperty.Present).text)
                assertEquals(0, c.subscriptionIdentifiers.size, "between the server and this client")
            }
        }

    @Test
    fun aMessageWithoutPropertiesHasNone() =
        runTest {
            val reader =
                reader(this) { mqtt, m ->
                    assertSame(ReceivedRequest.NoResponseTopic, mqtt.requestOf(m))
                    m.properties5.correlationData({ "none" }, { "some" }) + m.properties5.responseTopic
                }
            reader.receive(WireProperties.None)
            assertEquals(listOf("noneAbsent"), reader.seen)
        }

    // ── answering ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aResponseGoesToTheResponseTopicWithTheSameCorrelationData_4_10_1() =
        runTest {
            val (r, asked) = answerable(this)
            // The handler that got the request has returned: what is needed was copied.
            val answer = backgroundScope.launchAnswer { asked.respond(payload("42"), Confirmed.AtLeastOnce) }
            r.rig.step()
            val sent = written(r.rig.packets().single())
            assertEquals("asker/replies", sent.topic)
            assertEquals("42", sent.payload)
            assertEquals("0102ff", (sent.correlation as BinaryProperty.Present).bytes.hex())
            r.rig.feed(V5.ack(PacketType.PubAck, sent.id, 0))
            assertIs<RespondResult.Acked>(answer())
        }

    @Test
    fun aRequestWithoutCorrelationDataIsRespondedToWithoutIt_4_10_1() =
        runTest {
            val reader = reader(this) { mqtt, m -> mqtt.requestOf(m) }
            reader.receive(WireProperties.None.withResponseTopic(TextProperty.Present("asker/replies")))
            val asked = assertIs<ReceivedRequest.Answerable>(reader.seen.single())
            val answer = backgroundScope.launchAnswer { asked.respondAtMostOnce(payload("42")) }
            reader.r.rig.step()
            assertSame(Qos0RespondResult.Sent, answer())
            assertSame(
                BinaryProperty.Absent,
                written(
                    reader.r.rig
                        .packets()
                        .single(),
                ).correlation,
            )
        }

    @Test
    fun twoRespondsAtTheSameMomentSendOneResponse() =
        runTest {
            val (r, asked) = answerable(this)
            val first = backgroundScope.launchAnswer { asked.respond(payload("1"), Confirmed.AtLeastOnce) }
            val second = backgroundScope.launchAnswer { asked.respond(payload("2"), Confirmed.AtLeastOnce) }
            r.rig.step()
            assertSame(RespondResult.AlreadyAnswered, second())
            val sent = written(r.rig.packets().single())
            r.rig.feed(V5.ack(PacketType.PubAck, sent.id, 0))
            assertIs<RespondResult.Acked>(first())
            val third = backgroundScope.launchAnswer { asked.respondAtMostOnce(payload("3")) }
            r.rig.step()
            assertSame(Qos0RespondResult.AlreadyAnswered, third())
        }

    @Test
    fun aResponseThatNeverLeftMayBeGivenAgain() =
        runTest {
            val (r, asked) = answerable(this)
            r.rig.link.lose()
            r.rig.step()
            val offline = backgroundScope.launchAnswer { asked.respondAtMostOnce(payload("1")) }
            r.rig.step()
            assertSame(OfflineNow, assertIs<Qos0RespondResult.NotSent>(offline()).why)
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(com.ditchoom.mqtt.SessionPresent.Present)
            val again = backgroundScope.launchAnswer { asked.respondAtMostOnce(payload("2")) }
            r.rig.step()
            assertSame(Qos0RespondResult.Sent, again())
        }

    @Test
    fun aResponseThatMayHaveArrivedIsNotSentAgain() =
        runTest {
            val (r, asked) = answerable(this)
            val first = backgroundScope.launchAnswer { asked.respond(payload("1"), Confirmed.AtLeastOnce) }
            r.rig.step()
            r.rig.packets()
            r.relink(com.ditchoom.mqtt.SessionPresent.Absent)
            assertSame(SessionDiscarded, assertIs<RespondResult.SentNoAck>(first()).why)
            val again = backgroundScope.launchAnswer { asked.respond(payload("2"), Confirmed.AtLeastOnce) }
            r.rig.step()
            assertSame(RespondResult.AlreadyAnswered, again())
        }

    /** A session with one caller's place, which a publish of the test holds: a response has to wait for it. */
    private class Full(
        val r: RequestRig,
        val asked: ReceivedRequest.Answerable,
        val holderId: Int,
    )

    private suspend fun full(scope: TestScope): Full {
        val one = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))
        val (r, asked) = answerable(scope, one)
        r.mqtt.publishTracked(TopicName.of("holds/the/place"), payload("x"), Confirmed.AtLeastOnce)
        r.rig.step()
        return Full(r, asked, r.rig.publishId(r.rig.packets().single(), "holds/the/place"))
    }

    private suspend fun Full.respondsNow(scope: TestScope) {
        val again = scope.backgroundScope.launchAnswer { asked.respond(payload("second"), Confirmed.AtLeastOnce) }
        r.rig.step()
        val sent = r.rig.packets().map { written(it) }
        assertEquals(listOf("second"), sent.map { it.payload }, "one response, the second one's")
        r.rig.feed(V5.ack(PacketType.PubAck, sent.single().id, 0))
        assertIs<RespondResult.Acked>(again())
    }

    @Test
    fun aRespondCancelledBeforeItHadAPlaceGivesTheRequestBack() =
        runTest {
            val f = full(this)
            val first = backgroundScope.launch { f.asked.respond(payload("first"), Confirmed.AtLeastOnce) }
            f.r.rig.step()
            first.cancel()
            f.r.rig.step()
            f.r.rig.feed(V5.ack(PacketType.PubAck, f.holderId, 0))
            f.respondsNow(this)
        }

    /** The place comes free and the caller leaves before either is acted on, in both orders. */
    @Test
    fun aRespondCancelledInTheMomentItGetsItsPlaceGivesTheRequestBack() =
        runTest {
            for (cancelFirst in listOf(true, false)) {
                val f = full(this)
                val first = backgroundScope.launch { f.asked.respond(payload("first"), Confirmed.AtLeastOnce) }
                f.r.rig.step()
                if (cancelFirst) first.cancel()
                f.r.rig.link
                    .feed(V5.ack(PacketType.PubAck, f.holderId, 0))
                first.cancel()
                f.r.rig.step()
                f.respondsNow(this)
            }
        }

    @Test
    fun aQos0RespondCancelledBeforeItHadAPlaceGivesTheRequestBackToo() =
        runTest {
            val f = full(this)
            val first = backgroundScope.launch { f.asked.respondAtMostOnce(payload("first")) }
            f.r.rig.step()
            first.cancel()
            f.r.rig.step()
            f.r.rig.feed(V5.ack(PacketType.PubAck, f.holderId, 0))
            f.respondsNow(this)
        }

    /** The response is in the queue: it goes on without its caller, and it is the one answer. */
    @Test
    fun aRespondCancelledAfterItWasPlacedIsStillTheAnswer() =
        runTest {
            val (r, asked) = answerable(this)
            r.rig.link.lose()
            r.rig.step()
            val first = backgroundScope.launch { asked.respond(payload("first"), Confirmed.AtLeastOnce) }
            r.rig.step()
            first.cancel()
            r.rig.step()
            val second = backgroundScope.launchAnswer { asked.respond(payload("second"), Confirmed.AtLeastOnce) }
            r.rig.step()
            assertSame(RespondResult.AlreadyAnswered, second())
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(com.ditchoom.mqtt.SessionPresent.Present)
            assertEquals(listOf("first"), r.rig.packets().map { written(it).payload })
        }

    /** The turn follows the message, not its caller: one that left the queue unsent, after its caller had gone, answered nothing. */
    @Test
    fun aQueuedResponseTakenBackAfterItsCallerLeftGivesTheRequestBack() =
        runTest {
            val (r, asked) = answerable(this)
            r.rig.link.lose()
            r.rig.step()
            val first = backgroundScope.launch { asked.respond(payload("first"), Confirmed.AtLeastOnce) }
            r.rig.step()
            first.cancel()
            r.rig.step()
            assertEquals(
                Cancellation.Cancelled,
                r.mqtt
                    .outgoing()
                    .single()
                    .cancel(),
            )
            r.rig.step()
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(com.ditchoom.mqtt.SessionPresent.Present)
            Full(r, asked, 0).respondsNow(this)
        }

    @Test
    fun aRequesterThatIsGoneIsWhatTheServerSaysAndNothingMore_3_4_2_1() =
        runTest {
            val (r, asked) = answerable(this)
            val answer = backgroundScope.launchAnswer { asked.respond(payload("1"), Confirmed.AtLeastOnce) }
            r.rig.step()
            r.rig.feed(V5.ack(PacketType.PubAck, written(r.rig.packets().single()).id, 0x10))
            val reason = assertIs<AckReason.Given>(assertIs<RespondResult.Acked>(answer()).reason)
            assertEquals(0x10, reason.code.wire)
        }
}
