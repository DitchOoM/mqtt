package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What happens to queued messages while no link is up: it happens then, not when the next link comes. Virtual time; nothing dials. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class OfflinePassTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("off/t")

    /** One caller's place: a message that keeps it keeps everybody out. */
    private fun rig(scope: TestScope) =
        ClientRig(proto, scope, MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1)))

    @Test
    fun aMessageTakenBackBeforeAnyLinkGivesItsPlaceBackAtOnce() =
        runTest {
            val r = rig(this)
            r.start()
            repeat(3) {
                val handle = r.mqtt.publishTracked(topic, payload("m$it"), Confirmed.AtLeastOnce)
                r.step()
                assertEquals(1, r.mqtt.outgoingCount)
                assertEquals(Retraction.TakenBack, handle.takeBack())
                r.step()
                assertEquals(0, r.mqtt.core.unsettled(), "the place is free, with no link")
                assertEquals(0, r.mqtt.outgoingCount)
                assertEquals(emptyList(), r.mqtt.outgoing())
                assertSame(PublishTakenBack, assertIs<PublishResult.NotSent>(handle.await()).why)
            }
            // The one sent is the one nobody took back.
            r.mqtt.publishTracked(topic, payload("last"), Confirmed.AtLeastOnce)
            r.reconnect()
            assertEquals(1, r.packets().size)
        }

    @Test
    fun aCallerThatWaitsIsToldWhenItsMessageIsTakenBackFromTheList() =
        runTest {
            val r = rig(this)
            r.start()
            val answer = backgroundScope.launchAnswer { r.mqtt.publish(topic, payload("m"), Confirmed.ExactlyOnce) }
            r.step()
            assertEquals(
                Retraction.TakenBack,
                r.mqtt
                    .outgoing()
                    .single()
                    .takeBack(),
            )
            r.step()
            assertSame(PublishTakenBack, assertIs<PublishResult.NotSent>(answer()).why)
            assertEquals(0, r.mqtt.core.unsettled())
        }

    /** The session took it in while a link was up and did not write it (no room); then the link broke. */
    @Test
    fun aMessageALinkTookInAndDidNotWriteIsTakenBackWhileOfflineToo() =
        runTest {
            val r = rig(this)
            r.live()
            r.link.room(0)
            val handle = r.mqtt.publishTracked(topic, payload("m"), Confirmed.AtLeastOnce)
            r.step()
            r.link.lose()
            r.step()
            assertEquals(Retraction.TakenBack, handle.takeBack())
            r.step()
            assertEquals(0, r.mqtt.core.unsettled())
            assertSame(PublishTakenBack, assertIs<PublishResult.NotSent>(handle.await()).why)
        }

    private val filter = TopicFilter.of("off/#")

    @Test
    fun aSubscribeWhoseCallerLeftBeforeAnyLinkGivesItsPlaceBackAtOnce() =
        runTest {
            val r = rig(this)
            r.start()
            repeat(3) {
                val caller = backgroundScope.launch { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
                r.step()
                assertEquals(1, r.mqtt.core.unsettled())
                caller.cancel()
                r.step()
                assertEquals(0, r.mqtt.core.unsettled(), "the place is free, with no link")
            }
            r.mqtt.publishTracked(topic, payload("in its place"), Confirmed.AtLeastOnce)
            r.reconnect()
            assertEquals(listOf("32"), r.packets().map { it.take(2) }, "the publish, and no SUBSCRIBE")
        }

    @Test
    fun aSubscribeALinkTookInAndDidNotWriteGivesItsPlaceBackWhenItsCallerLeaves() =
        runTest {
            val r = rig(this)
            r.live()
            r.link.room(0)
            val caller = backgroundScope.launch { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
            r.step()
            r.link.lose()
            r.step()
            caller.cancel()
            r.step()
            assertEquals(0, r.mqtt.core.unsettled())
        }

    /** The first caller sent it for both: it stays, with its place, while the other one reads the filter. */
    @Test
    fun aSubscribeAnotherReaderWaitsForStaysWhenItsCallerLeaves() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            val first = backgroundScope.launch { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
            r.step()
            var ran = false
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { ran = true } }
            r.step()
            first.cancel()
            r.step()
            assertEquals(1, r.mqtt.core.unsettled(), "it is still wanted")
            r.reconnect()
            r.feed(proto.subAck(r.listId(r.packets().single()), QoS.AtLeastOnce))
            assertIs<SubscribeResult.Acked<Unit>>(second())
            assertTrue(ran)
        }

    /** Everybody left, and then somebody asks for the same filter: that is a new SUBSCRIBE, sent once. */
    @Test
    fun aReaderThatComesAfterTheLastOneLeftAsksAfresh() =
        runTest {
            val r = rig(this)
            r.start()
            val first = backgroundScope.launch { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
            r.step()
            first.cancel()
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
            r.step()
            r.reconnect()
            r.feed(proto.subAck(r.listId(r.packets().single()), QoS.AtLeastOnce))
            assertIs<SubscribeResult.Acked<Unit>>(second())
        }

    /** The broker may hold this one ([MQTT-4.1.0-1]): it is undone on the next link, and keeps its place until then. */
    @Test
    fun aWrittenSubscribeKeepsItsPlaceUntilTheBrokerIsAsked() =
        runTest {
            val r = rig(this)
            r.live()
            val caller = backgroundScope.launch { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { } }
            r.step()
            r.packets()
            r.link.lose()
            r.step()
            caller.cancel()
            r.step()
            assertEquals(1, r.mqtt.core.unsettled())
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertEquals("a2", r.packets().single().take(2), "UNSUBSCRIBE")
        }

    @Test
    fun aMessageWrittenBeforeTheLinkBrokeCannotBeTakenBackAndStaysListed() =
        runTest {
            val r = rig(this)
            r.live()
            val handle = r.mqtt.publishTracked(topic, payload("m"), Confirmed.AtLeastOnce)
            r.step()
            r.link.lose()
            r.step()
            assertEquals(Retraction.TooLate, handle.takeBack())
            val listed = r.mqtt.outgoing().single()
            assertSame(PublishState.Open.Written, assertIs<OutgoingState.Open>(listed.state).state)
        }

    @Test
    fun theOrderOfTheQueueSurvivesATakeBackInItsMiddle() =
        runTest {
            val r = ClientRig(proto, this)
            r.start()
            val handles = List(3) { r.mqtt.publishTracked(topic, payload("m$it"), Confirmed.AtLeastOnce) }
            r.step()
            assertEquals(Retraction.TakenBack, handles[1].takeBack())
            r.step()
            r.reconnect()
            val sent = r.packets()
            assertEquals(2, sent.size)
            assertTrue(sent[0].endsWith("6d30") && sent[1].endsWith("6d32"), "m0 then m2: $sent")
        }
}

/** What a [PublishHandle] shows: whoever ends it first says why, also when the session's end comes to the same message later. */
class HandleEndTests {
    @Test
    fun theFirstEndStands() {
        val shown = MutableStateFlow<PublishState>(PublishState.Open.Queued)
        val tracker = ShownState(shown)
        val takenBack = PublishState.Ended.Failed(PublishResult.notSent(PublishTakenBack) as PublishResult.Unacked)
        tracker.moved(takenBack)
        tracker.moved(PublishState.Ended.Failed(PublishResult.notSent(SessionDiscarded) as PublishResult.Unacked))
        tracker.moved(PublishState.Open.Written)
        assertSame(takenBack, shown.value)
    }
}

class Mqtt311OfflinePassTest : OfflinePassTests<Unit>(V311)

class Mqtt5OfflinePassTest : OfflinePassTests<DisconnectReason>(V5)

/** 5.0 §3.3.2.3.3: a message's lifetime runs while it waits, link or no link. */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5OfflineExpiryTests {
    private val topic = TopicName.of("off/t")

    private fun properties(seconds: Long) = PublishProperties.None.withMessageExpiry(Interval.seconds(seconds))

    private suspend fun ClientRig<*>.expiring(
        seconds: Long,
        qos: Confirmed = Confirmed.AtLeastOnce,
    ): PublishResult = (mqtt as Mqtt5).publish(topic, payload("m"), qos, Retain.NotRetained, properties(seconds))

    private fun ClientRig<*>.pass(seconds: Long) {
        clock.advance(seconds * 1_000_000_000L)
        step()
    }

    @Test
    fun aQueuedMessageExpiresAtItsTimeWithNoLinkUp_3_3_2_3_3() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            val short = backgroundScope.launchAnswer { r.expiring(10) }
            val long = backgroundScope.launchAnswer { r.expiring(20) }
            r.step()
            r.pass(9)
            assertEquals(2, r.mqtt.outgoingCount)
            r.pass(1)
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(short()).why)
            assertEquals(1, r.mqtt.outgoing().size)
            assertEquals(1, r.mqtt.core.unsettled(), "its place is free")
            r.pass(10)
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(long()).why)
            assertEquals(0, r.mqtt.core.queuedBytes())
        }

    @Test
    fun aMessageALinkTookInAndDidNotWriteExpiresAtItsTimeToo() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            r.link.room(0)
            val answer = backgroundScope.launchAnswer { r.expiring(10) }
            r.step()
            r.link.lose()
            r.step()
            r.pass(10)
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(answer()).why)
            assertEquals(0, r.mqtt.core.unsettled())
        }

    @Test
    fun aMessageBehindAFullWindowExpiresAtItsTimeOnALink_4_9() =
        runTest {
            val r = ClientRig(V5, this)
            r.live(connAck = V5.connAck(SessionPresent.Absent, 1))
            r.mqtt.publishTracked(topic, payload("first"), Confirmed.AtLeastOnce)
            val answer = backgroundScope.launchAnswer { r.expiring(10) }
            r.step()
            r.clock.advance(10_000_000_000)
            r.link.advance(0)
            r.step()
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(answer()).why)
        }

    /**
     * Written, not acknowledged, and the link broke. At its time its caller is told: it may have arrived, and it is over. The session still
     * owes the packet ([MQTT-4.4.0-1]) when the broker kept it, with nothing left of its lifetime.
     */
    @Test
    fun aWrittenMessageThatExpiresWhileOfflineIsToldAndStillResent_4_4_0_1() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val answer = backgroundScope.launchAnswer { r.expiring(10) }
            r.step()
            val id = r.publishId(r.packets().single(), "off/t")
            r.link.lose()
            r.step()
            r.pass(10)
            assertSame(MessageExpired, assertIs<PublishResult.SentNoAck>(answer()).why)
            r.pass(60)
            r.reconnect(SessionPresent.Present)
            val again = r.packets().single()
            assertEquals("3a", again.take(2), "DUP")
            assertTrue(again.contains("0200000000"), "no lifetime left: $again")
            r.feed(V5.ack(PacketType.PubAck, id, 0))
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(0, r.mqtt.outgoingCount)
        }

    /** While the link is up the broker has it, or is about to say so: its lifetime is the broker's to count. */
    @Test
    fun aWrittenMessageOnALinkThatIsUpIsNotTold() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val answer = backgroundScope.launchAnswer { r.expiring(10) }
            r.step()
            val id = r.publishId(r.packets().single(), "off/t")
            r.clock.advance(20_000_000_000)
            r.link.advance(0)
            r.step()
            r.feed(V5.ack(PacketType.PubAck, id, 0))
            assertIs<PublishResult.Acked>(answer())
        }

    /** Another message's end on the link does not make the client forget the time of one that is written. */
    @Test
    fun aWrittenMessageIsToldAtItsTimeAlsoWhenAnotherExpiredOnTheLinkBefore() =
        runTest {
            val r = ClientRig(V5, this)
            r.live(connAck = V5.connAck(SessionPresent.Absent, 1))
            val written = backgroundScope.launchAnswer { r.expiring(30) }
            r.step()
            val behind = backgroundScope.launchAnswer { r.expiring(10) }
            r.step()
            r.clock.advance(10_000_000_000)
            r.link.advance(0)
            r.step()
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(behind()).why)
            r.link.lose()
            r.step()
            r.pass(20)
            assertSame(MessageExpired, assertIs<PublishResult.SentNoAck>(written()).why)
        }

    /** The network monitor says that there is no network: the client dials at its slowest pace, and the queue lives on meanwhile. */
    @Test
    fun theQueueLivesOnWhileTheNetworkSaysOfflineAndIsSentWhenItSaysOtherwise() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            r.link.lose()
            r.step()
            r.transport.redial.offline()
            r.step()
            val expires = backgroundScope.launchAnswer { r.expiring(10) }
            val stays = backgroundScope.launchAnswer { r.expiring(1_000) }
            r.step()
            val takenBack = r.mqtt.publishTracked(topic, payload("back"), Confirmed.AtLeastOnce)
            r.step()
            assertEquals(Retraction.TakenBack, takenBack.takeBack())
            r.pass(10)
            assertSame(MessageExpired, assertIs<PublishResult.NotSent>(expires()).why)
            assertEquals(1, r.mqtt.core.unsettled(), "one is left, and only its place is taken")
            assertEquals(0, r.transport.waiting, "nothing is dialled: there is no network")
            r.transport.redial.dialNow()
            r.pass(1)
            r.reconnect(SessionPresent.Present)
            val sent = r.packets().single()
            assertTrue(sent.contains("02000003dd"), "989 of its 1,000 seconds are left: $sent")
            r.feed(V5.ack(PacketType.PubAck, r.publishId(sent, "off/t"), 0))
            assertIs<PublishResult.Acked>(stays())
        }

    @Test
    fun aResentMessageCarriesWhatIsLeftOfItsLifetime() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            backgroundScope.launchAnswer { r.expiring(100) }
            r.step()
            assertTrue(r.packets().single().contains("0200000064"))
            r.link.lose()
            r.step()
            r.pass(60)
            r.reconnect(SessionPresent.Present)
            assertTrue(r.packets().single().contains("0200000028"), "40 of 100 seconds")
        }

    @Test
    fun aMessageTheBrokerHasDoesNotExpireHere_4_3_3() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val handle =
                (r.mqtt as Mqtt5).core.publishTracked(topic, payload("m"), QoS.ExactlyOnce, Retain.NotRetained, properties(10))
            r.step()
            val id = r.publishId(r.packets().single(), "off/t")
            r.feed(V5.ack(PacketType.PubRec, id, 0))
            r.packets()
            r.link.lose()
            r.step()
            r.pass(60)
            assertIs<PublishState.Open.Acked>(handle.state.value)
            assertEquals(1, r.mqtt.outgoingCount)
            r.reconnect(SessionPresent.Present)
            assertEquals("62", r.packets().single().take(2), "PUBREL")
            r.feed(V5.ack(PacketType.PubComp, id, 0))
            assertIs<PublishState.Ended.Completed>(handle.state.value)
        }
}
