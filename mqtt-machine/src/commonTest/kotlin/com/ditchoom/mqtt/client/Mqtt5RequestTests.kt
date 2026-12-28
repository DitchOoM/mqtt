package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.client.RequestRig.Companion.connAck
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.ReplyTopic
import com.ditchoom.mqtt.v5.ResponseInformationRequest
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The asking side of 5.0's request and response (§4.10), packet by packet. Virtual time; the test is the broker and the responder. */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5RequestTests {
    private fun rig(
        scope: TestScope,
        connect: (Mqtt5Connect) -> Mqtt5Connect = { it },
    ) = RequestRig(scope, connect = connect)

    // ── the question and its response ───────────────────────────────────────────────────────────────────────────────

    @Test
    fun theFirstRequestSubscribesOnceAndTheQuestionWaitsForTheGrant_4_10() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val answer = r.ask()
            val subscribe = r.subscribe()
            // Topic filter clients/rig/replies, then the options byte: QoS 1, Retain Handling 2 (§3.8.3.1: no retained message).
            assertTrue(subscribe.endsWith("21"), "options: $subscribe")
            r.rig.feed(V5.subAckRaw(r.rig.listId(subscribe), 1))
            val q = r.question()
            assertEquals("q/t", q.topic)
            assertEquals("clients/rig/replies", q.responseTopic)
            r.ack(q)
            r.respond(q)
            assertEquals("answer", assertIs<RequestResult.Response<String>>(answer()).value)
            assertEquals(
                0,
                r.mqtt.core.requests
                    .openCount(),
            )
            assertEquals(0, r.mqtt.strayResponses)

            r.rig.packets()
            r.ask()
            assertEquals("clients/rig/replies", r.question().responseTopic, "the second request does not subscribe again")
        }

    @Test
    fun theCorrelationDataIsSixteenBytesAndNoNumberIsUsedTwice_3_3_2_3_6() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (first, q1) = r.asked()
            r.ack(q1)
            r.respond(q1)
            first()
            r.rig.packets()
            r.ask()
            val q2 = r.question()
            assertEquals("1122334455667788" + "0000000000000001", q1.correlation)
            assertNotEquals(q1.correlation, q2.correlation, "the first one is closed, and its number is not used again")
        }

    @Test
    fun twoOpenRequestsGetTheirOwnResponsesInAnyOrder() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (first, q1) = r.asked()
            val second = r.ask()
            val q2 = r.question()
            r.respond(q2, "two")
            r.respond(q1, "one")
            assertEquals("one", assertIs<RequestResult.Response<String>>(first()).value)
            assertEquals("two", assertIs<RequestResult.Response<String>>(second()).value)
        }

    @Test
    fun aResponseThatOvertakesThePubAckEndsTheRequest() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (answer, q) = r.asked()
            r.respond(q)
            assertIs<RequestResult.Response<String>>(answer())
            r.ack(q, reason = 0x10)
            assertEquals(0, r.mqtt.core.unsettled(), "the question's place is free")
        }

    @Test
    fun aResponseThatDoesNotDecodeIsUnreadable() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val answer =
                backgroundScope.launchAnswer {
                    r.mqtt.request<Int>(r.topic, payload("question"), Confirmed.AtLeastOnce) { throw IllegalArgumentException("no") }
                }
            r.rig.step()
            r.answerSubscribe()
            r.respond(r.question(), "garbled")
            val bad = assertIs<RequestResult.Unreadable>(answer())
            assertEquals("garbled", RequestRig.text(bad.bytes))
            // The reader goes on.
            r.rig.packets()
            val next = r.ask()
            r.respond(r.question())
            assertIs<RequestResult.Response<String>>(next())
        }

    /** The session has room for one call: the second question waits for the place of the first, as a publish does, handle or not. */
    @Test
    fun aRequestWaitsForAPlaceWhileALinkIsUp() =
        runTest {
            val one = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))
            val r = RequestRig(this, one)
            r.rig.live()
            val (first, q1) = r.asked()
            val second = r.ask()
            val third = r.mqtt.requestTracked(r.topic, payload("question"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            assertEquals(emptyList(), r.rig.packets(), "no place is free")
            assertEquals(
                3,
                r.mqtt.core.requests
                    .openCount(),
                "all are listed, so the loss of the reply topic would reach them",
            )
            r.ack(q1)
            val q2 = r.question()
            r.ack(q2)
            val q3 = r.question()
            r.respond(q1, "one")
            r.respond(q2, "two")
            r.respond(q3, "three")
            assertEquals("one", assertIs<RequestResult.Response<String>>(first()).value)
            assertEquals("two", assertIs<RequestResult.Response<String>>(second()).value)
            assertEquals("three", assertIs<RequestResult.Response<String>>(third.await()).value)
        }

    // ── what the server says about the question ─────────────────────────────────────────────────────────────────────

    @Test
    fun aRefusedQuestionIsRefusedAndNothingElseIs_3_4_2_1() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (answer, q) = r.asked()
            r.ack(q, reason = 0x87)
            assertEquals(0x87, assertIs<RequestResult.Refused>(answer()).code.wire)
        }

    @Test
    fun noMatchingSubscribersEndsItAtOnceAtBothQoS_3_4_2_1_and_3_5_2_1() =
        runTest {
            for ((qos, type) in listOf(Confirmed.AtLeastOnce to PacketType.PubAck, Confirmed.ExactlyOnce to PacketType.PubRec)) {
                val r = rig(this)
                r.rig.live()
                val (answer, q) = r.asked(qos)
                r.ack(q, type, reason = 0x10)
                assertSame(RequestResult.NoMatchingSubscribers, answer())
            }
        }

    @Test
    fun withoutThatCodeNothingIsConcludedHoweverLongItTakes() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val handle = r.mqtt.requestTracked(r.topic, payload("question"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            r.answerSubscribe()
            val q = r.question()
            r.ack(q)
            r.rig.clock.advance(1_000_000_000_000_000)
            r.rig.step()
            assertIs<RequestState.Open.Acked>(handle.state.value)
            r.respond(q)
            assertIs<RequestResult.Response<String>>(handle.await())
        }

    // ── stray responses ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aRepeatedAForeignAndAnUnmarkedMessageAreAcknowledgedCountedAndIgnored() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (answer, q) = r.asked()
            r.ack(q)
            r.rig.packets()
            r.respond("1122334455667788" + "00000000000000ff") // a number nobody has
            r.respond("aaaaaaaaaaaaaaaa" + "0000000000000001") // another client's
            r.respond("0000000000000001") // too short
            r.respond("") // none
            assertEquals(4, r.mqtt.strayResponses)
            assertEquals(4, r.rig.packets().count { it.startsWith("40") }, "each is acknowledged")
            assertEquals(
                1,
                r.mqtt.core.requests
                    .openCount(),
                "the request still waits",
            )
            r.respond(q)
            r.respond(q, "again")
            assertEquals("answer", assertIs<RequestResult.Response<String>>(answer()).value)
            assertEquals(5, r.mqtt.strayResponses)
        }

    @Test
    fun aResponseToTheProcessBeforeARestartIsAStrayOne() =
        runTest {
            val before = RequestRig(this, correlation = 0x0A0A0A0A0A0A0A0AL)
            before.rig.live()
            val (_, old) = before.asked()
            // The same client id, a new process: its first number is the old one's first number too.
            val after = RequestRig(this, correlation = 0x0B0B0B0B0B0B0B0BL)
            after.rig.live()
            val (answer, q) = after.asked()
            assertEquals(old.correlation.takeLast(16), q.correlation.takeLast(16))
            after.respond(old, "to the old one")
            assertEquals(1, after.mqtt.strayResponses)
            after.respond(q, "to the new one")
            assertEquals("to the new one", assertIs<RequestResult.Response<String>>(answer()).value)
        }

    @Test
    fun theSecureSourceGivesEachClientAPrefixOfItsOwn() {
        assertEquals(64, List(64) { correlationPrefix() }.toSet().size)
    }

    // ── the caller leaves ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aCancelledRequestIsForgottenAtOnceAndItsResponseIsAStrayOne() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val caller = backgroundScope.launch { r.mqtt.request(r.topic, payload("question"), Confirmed.AtLeastOnce, RequestRig::text) }
            r.rig.step()
            r.answerSubscribe()
            val q = r.question()
            caller.cancel()
            r.rig.step()
            assertEquals(
                0,
                r.mqtt.core.requests
                    .openCount(),
            )
            r.respond(q)
            assertEquals(1, r.mqtt.strayResponses)
        }

    @Test
    fun cancellingTheFirstCallerDoesNotTakeTheSecondOneDown() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val first = backgroundScope.launch { r.mqtt.request(r.topic, payload("first"), Confirmed.AtLeastOnce, RequestRig::text) }
            r.rig.step()
            val second = r.ask()
            first.cancel()
            r.rig.step()
            r.answerSubscribe()
            val q = r.question()
            r.respond(q)
            assertIs<RequestResult.Response<String>>(second())
        }

    @Test
    fun aRequestCancelledBeforeItsQuestionWasPlacedSendsNothingAndGivesItsMemoryBack() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val caller = backgroundScope.launch { r.mqtt.request(r.topic, payload("question"), Confirmed.AtLeastOnce, RequestRig::text) }
            r.rig.step()
            assertTrue(r.mqtt.core.queuedBytes() > 0, "its copy counts against the queue's bytes")
            caller.cancel()
            r.rig.step()
            assertEquals(0, r.mqtt.core.queuedBytes())
            r.answerSubscribe()
            assertEquals(emptyList(), r.rig.packets())
        }

    // ── the reply subscription ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun twoRequestsAtOnceSendOneSubscribeAndItsRefusalEndsBoth_andALaterOneAsksAgain() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val a = backgroundScope.launchAnswer { r.mqtt.request(r.topic, payload("a"), Confirmed.AtLeastOnce, RequestRig::text) }
            val b = backgroundScope.launchAnswer { r.mqtt.request(r.topic, payload("b"), Confirmed.AtLeastOnce, RequestRig::text) }
            r.rig.step()
            r.answerSubscribe(0x87)
            for (answer in listOf(a, b)) {
                val why = assertIs<RequestResult.NotSent>(answer()).why
                assertEquals(0x87, assertIs<ReplyTopicRefused>(why).code.wire)
            }
            assertEquals(0, r.mqtt.core.queuedBytes())
            val later = r.ask()
            r.answerSubscribe()
            r.respond(r.question())
            assertIs<RequestResult.Response<String>>(later())
        }

    @Test
    fun whereResponsesGo_4_10_1() =
        runTest {
            class Row(
                val clientId: String,
                val connAck: ConnAckProperties,
                val asks: ResponseInformationRequest,
                val chosen: ReplyTopic,
                val goes: String,
            )
            val no = ResponseInformationRequest.NotRequested
            val yes = ResponseInformationRequest.Requested
            val auto = ReplyTopic.Automatic
            val none = ConnAckProperties.None

            fun info(text: String) = none.withResponseInformation(TextProperty.Present(text))
            val long = "x".repeat(65_520)
            val table =
                listOf(
                    Row("a", none, no, auto, "clients/a/replies"),
                    Row("a/b", none, no, auto, "clients/a/b/replies"),
                    Row("a+b", none, no, auto, "NoReplyTopic(from=ClientId)"),
                    Row("a#", none, no, auto, "NoReplyTopic(from=ClientId)"),
                    // 65,520 bytes and what is around them are longer than any topic (§1.5.4).
                    Row("", none.withAssignedClientIdentifier(TextProperty.Present(long)), no, auto, "NoReplyTopic(from=ClientId)"),
                    Row("", none.withAssignedClientIdentifier(TextProperty.Present("srv-1")), no, auto, "clients/srv-1/replies"),
                    Row("a", info("tenant/7"), yes, auto, "tenant/7/replies"),
                    Row("a", info("tenant/7/"), yes, auto, "tenant/7/replies"),
                    Row("a", none, yes, auto, "clients/a/replies"),
                    Row("a", info("tenant/#"), yes, auto, "NoReplyTopic(from=ResponseInformation)"),
                    Row("a", info("\$share/g/t"), yes, auto, "NoReplyTopic(from=ResponseInformation)"),
                    Row("a", info("tenant/7"), yes, ReplyTopic.At(TopicName.of("mine")), "mine"),
                    Row("a", none, no, ReplyTopic.At(TopicName.of("\$share/g/t")), "NoReplyTopic(from=Named)"),
                )
            val wrong = ArrayList<String>()
            for (row in table) {
                val r =
                    rig(this) {
                        Mqtt5Connect(row.clientId)
                            .withKeepAlive(it.keepAlive)
                            .withProperties(ConnectProperties.Default.withResponseInformation(row.asks))
                            .withReplyTopic(row.chosen)
                    }
                // Asked before the CONNACK, which is what tells some of them.
                r.rig.start()
                val answer = r.ask()
                r.rig.reconnect(connAck = connAck(properties = row.connAck))
                val written = r.rig.packets()
                val goes =
                    if (written.isEmpty()) {
                        assertIs<RequestResult.NotSent>(answer()).why.toString().substringAfterLast('/')
                    } else {
                        r.rig.feed(
                            V5.subAckRaw(r.rig.listId(written.single()), 1),
                        )
                        r.question().responseTopic
                    }
                if (goes !=
                    row.goes
                ) {
                    wrong += "'${row.clientId.take(8)}' ${row.connAck.responseInformation} ${row.chosen}: ${row.goes}, got $goes"
                }
                backgroundScope.launch { r.mqtt.close() }
            }
            assertEquals(emptyList(), wrong)
        }

    @Test
    fun onAFreshSessionTheReplyTopicIsSubscribedBeforeAWaitingQuestionIsWritten() =
        runTest {
            val r = rig(this)
            r.rig.live()
            // Another filter, subscribed first: it is asked for again after the reply topic.
            r.rig.subscribed(
                MqttSubscribe(
                    com.ditchoom.mqtt.TopicFilter
                        .of("other"),
                    ClientRig.QOS1,
                ),
            )
            val (first, q) = r.asked()
            r.respond(q)
            first()
            r.rig.link.lose()
            r.rig.step()
            val waiting = r.ask()
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(SessionPresent.Absent)
            val written = r.rig.packets()
            assertEquals("82", written[0].take(2), "SUBSCRIBE first: $written")
            assertTrue(written[0].endsWith("21"), "and it is the reply topic's: $written")
            r.respond(RequestRig.questionIn(written.first { it.startsWith("32") }))
            assertIs<RequestResult.Response<String>>(waiting())
        }

    @Test
    fun aReplyTopicRefusedOnAFreshSessionEndsWhatCannotBeAnsweredAnyMore() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (first, q) = r.asked()
            r.respond(q)
            first()
            r.rig.link.lose()
            r.rig.step()
            val waiting = r.ask()
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(SessionPresent.Absent)
            val written = r.rig.packets()
            val question = RequestRig.questionIn(written.single { it.startsWith("32") })
            r.rig.feed(
                V5.subAckRaw(r.rig.listId(written.single { it.startsWith("82") }), 0x87),
            )
            r.ack(question)
            val why = assertIs<RequestResult.NoResponse>(waiting()).why
            assertEquals(0x87, assertIs<ReplyTopicRefused>(why).code.wire)
            assertEquals(
                0,
                r.mqtt.core.requests
                    .openCount(),
            )
        }

    /** The question waits behind a full window (§4.9) when the server refuses the reply topic: it is taken out of the queue, not asked in vain. */
    @Test
    fun aQuestionNotWrittenWhenTheReplyTopicIsRefusedIsNotSent() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val (first, q) = r.asked()
            r.respond(q)
            first()
            r.rig.link.lose()
            r.rig.step()
            r.mqtt.publishTracked(TopicName.of("other"), payload("takes the window"), Confirmed.AtLeastOnce)
            val waiting = r.ask()
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(connAck = connAck(properties = ConnAckProperties.None.withReceiveMaximum(ReceiveMaximum.of(1))))
            val written = r.rig.packets()
            assertEquals(1, written.count { it.startsWith("32") }, "only the publish before it")
            r.rig.feed(V5.subAckRaw(r.rig.listId(written.single { it.startsWith("82") }), 0x87))
            val why = assertIs<RequestResult.NotSent>(waiting()).why
            assertEquals(0x87, assertIs<ReplyTopicRefused>(why).code.wire)
            assertEquals(1, r.mqtt.outgoingCount, "the publish is the only one left")
        }

    // ── handles ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aHandleShowsEachStepAndCanBeTakenBackUntilTheQuestionIsWritten() =
        runTest {
            val r = rig(this)
            r.rig.start()
            val handle = r.mqtt.requestTracked(r.topic, payload("question"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            assertSame(RequestState.Open.Queued, handle.state.value)
            r.rig.reconnect()
            r.answerSubscribe()
            assertSame(RequestState.Open.Written, handle.state.value)
            val q = r.question()
            assertEquals(Retraction.TooLate, handle.takeBack())
            r.ack(q)
            assertIs<RequestState.Open.Acked>(handle.state.value)
            r.respond(q)
            assertIs<RequestResult.Response<String>>(assertIs<RequestState.Ended<String>>(handle.state.value).result)
            assertEquals(Retraction.TooLate, handle.takeBack())
        }

    @Test
    fun aHandleTakenBackBeforeTheGrantAndOneInTheQueueSendNothing() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val early = r.mqtt.requestTracked(r.topic, payload("early"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            assertEquals(Retraction.TakenBack, early.takeBack())
            assertSame(PublishTakenBack, assertIs<RequestResult.NotSent>(early.await()).why)
            r.rig.step()
            assertEquals(0, r.mqtt.core.queuedBytes(), "its memory is back before the grant")
            r.answerSubscribe()
            assertEquals(emptyList(), r.rig.packets())

            r.rig.link.lose()
            r.rig.step()
            val queued = r.mqtt.requestTracked(r.topic, payload("queued"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            assertEquals(1, r.mqtt.outgoingCount)
            assertEquals(Retraction.TakenBack, queued.takeBack())
            assertEquals(
                0,
                r.mqtt.core.requests
                    .openCount(),
            )
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(SessionPresent.Present)
            assertEquals(emptyList(), r.rig.packets())
        }

    @Test
    fun aHandleAskedOfAClientThatIsOverIsNotSent() =
        runTest {
            val r = rig(this)
            r.rig.live()
            val open = r.mqtt.requestTracked(r.topic, payload("open"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            r.mqtt.close()
            r.rig.step()
            r.rig.link.lose()
            r.rig.step()
            assertIs<RequestResult.NotSent>(open.await())
            val late = r.mqtt.requestTracked(r.topic, payload("late"), Confirmed.AtLeastOnce, RequestRig::text)
            assertSame(End.WeFinished, assertIs<RequestResult.NotSent>(late.await()).why)
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    // ── QoS 0 ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aQos0QuestionIsNotSentOfflineAndOtherwiseWaitsForItsResponse() =
        runTest {
            val r = rig(this)
            r.rig.start()
            val offline = backgroundScope.launchAnswer { r.mqtt.requestAtMostOnce(r.topic, payload("q"), RequestRig::text) }
            r.rig.step()
            assertSame(OfflineNow, assertIs<Qos0RequestResult.NotSent>(offline()).why)
            r.rig.reconnect()
            assertEquals(emptyList(), r.rig.packets(), "nothing was asked for it")
            val online = backgroundScope.launchAnswer { r.mqtt.requestAtMostOnce(r.topic, payload("q"), RequestRig::text) }
            r.rig.step()
            r.answerSubscribe()
            val q = r.question()
            assertEquals("30", q.packet.take(2))
            r.respond(q, delivery = Delivery.AtMostOnce)
            assertEquals("answer", assertIs<Qos0RequestResult.Response<String>>(online()).value)
        }
}
