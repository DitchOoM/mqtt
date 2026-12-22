@file:OptIn(ExperimentalCoroutinesApi::class, RecordsRealBytes::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Credentials
import com.ditchoom.mqtt.v5.Authentication
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Credentials
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.assertNoSecretsRecorded
import com.ditchoom.sansio.testkit.play
import com.ditchoom.sansio.testkit.startOn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A recorded client replays the same from its file, whatever it went through: what it wrote, when it dialled, and how each call went.
 * (Every other test on a [ClientRig] is replayed from memory as well: [RigReplays].)
 */
class ReplayTests {
    private val again = MqttSettings.Default.withReconnect(Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) })
    private val topic = TopicName.of("replayed/topic")

    /** What the client went through, through a file: the same, with every input delivered; answers how each call went. */
    private fun ClientRig<*>.replaysFromItsFile(): List<String> {
        val file = recorder.recording().encode(BufferFactory.managed(), protocol.name, RealBytesOnCi.Allow)
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, BufferFactory.managed()))
        val played = play(back, protocol)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        val calls = played.calls.map { "${it.answer}" }
        played.close()
        back.release()
        return calls
    }

    @Test
    fun publishesAndMessagesAtEachQos() {
        for (proto in listOf<Proto<*>>(V311, V5)) {
            runTest {
                @Suppress("UNCHECKED_CAST")
                val r = ClientRig(proto as Proto<Any>, this)
                r.live()
                val sub = r.subscribed(MqttSubscribe(TopicFilter.of("in/#"), QoS.ExactlyOnce))
                val got = ArrayList<String>()
                backgroundScope.launch { sub.readEach { got += "${it.topic}" } }
                r.step()
                backgroundScope.launch { r.mqtt.publishAtMostOnce(topic, "zero".toReadBuffer()) }
                r.step()
                backgroundScope.launch { r.mqtt.publish(topic, "one".toReadBuffer(), Confirmed.AtLeastOnce) }
                backgroundScope.launch { r.mqtt.publish(topic, "two".toReadBuffer(), Confirmed.ExactlyOnce) }
                r.step()
                val sent = r.packets()
                assertEquals(3, sent.size, "$sent")
                val one = r.publishId(sent[1], "$topic")
                val two = r.publishId(sent[2], "$topic")
                r.feed(proto.ack(PacketType.PubAck, one, 0))
                r.feed(proto.ack(PacketType.PubRec, two, 0))
                r.feed(proto.ack(PacketType.PubComp, two, 0))
                r.publishIn(com.ditchoom.mqtt.Delivery.AtMostOnce, "in/a", "a")
                r.publishIn(ClientRig.q1(7), "in/b", "b")
                r.publishIn(ClientRig.q2(8), "in/c", "c")
                r.feed(proto.ack(PacketType.PubRel, 8, 0))
                assertEquals(listOf("in/a", "in/b", "in/c"), got)
                r.mqtt.close()
                r.step()
                r.link.finish()
                r.step()
                val calls = r.replaysFromItsFile()
                val went = calls.map { call -> Regex("MqttOutcome\\((\\w+)").findAll(call).map { it.groupValues[1] }.toList() }
                assertEquals(
                    listOf(
                        listOf("Answered"),
                        listOf("Written"),
                        listOf("Written", "Acked"),
                        listOf("Written", "Received", "Completed"),
                        listOf("Written"),
                    ),
                    went,
                    "SUBSCRIBE, a publish at each QoS, DISCONNECT",
                )
            }
        }
    }

    @Test
    fun aMessageKeepsItsPropertiesItsTopicAliasAndWhatIsLeftOfItsLifetime() =
        runTest {
            val r = ClientRig(V5, this, again, topicAliasMaximum = 4)
            val client = r.mqtt as Mqtt5
            r.start()
            val given =
                PublishProperties.None
                    .withMessageExpiry(Interval.seconds(100))
                    .withContentType(TextProperty.Present("text/plain"))
                    .withResponseTopic(TextProperty.Present("back/here"))
                    .withCorrelationData(BinaryProperty.Present("c-1".toReadBuffer()))
            // Queued with no link up: it waits, and carries what is left of its lifetime.
            backgroundScope.launch { client.publish(topic, "late".toReadBuffer(), Confirmed.AtLeastOnce, Retain.NotRetained, given) }
            r.step()
            r.clock.advance(30_000_000_000)
            r.reconnect()
            val sent = r.packets().single()
            assertTrue("0200000046" in sent, "70 of 100 seconds are left: $sent")
            r.replaysFromItsFile()
        }

    @Test
    fun aLostLinkResendsAndTheSubscriptionIsAskedAgain() =
        runTest {
            val r = ClientRig(V311, this, again)
            r.live()
            val _ = r.subscribed(MqttSubscribe(TopicFilter.of("in/#"), QoS.AtLeastOnce))
            backgroundScope.launch { r.mqtt.publish(topic, "one".toReadBuffer(), Confirmed.AtLeastOnce) }
            r.step()
            val id = r.publishId(r.packets().single(), "$topic")
            r.link.lose()
            r.step()
            r.clock.advance(1)
            r.step()
            r.reconnect(SessionPresent.Present)
            val again = r.packets().single()
            assertTrue(again.startsWith("3a"), "sent again, as a duplicate: $again")
            r.feed(V311.ack(PacketType.PubAck, id, 0))
            r.replaysFromItsFile()
        }

    /** The server breaks a rule of 5.0: the client dials again at once, and the old link still says its DISCONNECT. */
    @Test
    fun theOldLinksLastEventsAreNotTheNewLinks() =
        runTest {
            val r = ClientRig(V5, this, again, automatic = true)
            r.live()
            r.feed(
                bytes {
                    it.writeByte(0)
                    it.writeByte(0)
                },
            )
            val old = r.link
            r.clock.advance(1)
            r.step()
            r.reconnect(SessionPresent.Present)
            old.finish()
            r.step()
            val ended =
                r.recorder
                    .recording()
                    .all
                    .map { it.fact }
                    .filterIsInstance<LinkEnded>()
            assertEquals(listOf(1), ended.map { it.link.raw }, "the new link did not end")
            r.replaysFromItsFile()
        }

    @Test
    fun aRequestAndItsAnswer() =
        runTest {
            val r = RequestRig(this)
            r.rig.live()
            val (answer, question) = r.asked()
            r.ack(question)
            r.respond(question)
            assertIs<RequestResult.Response<String>>(answer())
            r.rig.replaysFromItsFile()
        }

    /** 3.1.1 finds the session of an earlier process and wipes it with a clean link: one dial, two links, then the one that is kept. */
    @Test
    fun theWipeOfAnEarlierSession() =
        runTest {
            val r = ClientRig(V311, this, again, automatic = true)
            r.start()
            for (present in listOf(SessionPresent.Present, SessionPresent.Absent)) {
                val link = r.transport.open()
                link.writtenHex()
                link.feed(V311.connAck(present, 0xFFFF))
                r.step()
                link.finish()
                r.step()
            }
            r.reconnect()
            backgroundScope.launch { r.mqtt.publish(topic, "one".toReadBuffer(), Confirmed.AtLeastOnce) }
            r.step()
            r.replaysFromItsFile()
        }

    @Test
    fun aMessageTakenBackWhileOfflineAndOneTakenBackBehindAFullQuota() =
        runTest {
            val r = ClientRig(V5, this, again)
            r.start()
            val offline = r.mqtt.publishTracked(topic, "gone".toReadBuffer(), Confirmed.AtLeastOnce)
            r.step()
            assertEquals(Retraction.TakenBack, offline.takeBack())
            r.step()
            // The server takes one message at a time: the second waits in the lane's own queue.
            r.reconnect(connAck = V5.connAck(SessionPresent.Absent, 1))
            r.mqtt.publishTracked(topic, "first".toReadBuffer(), Confirmed.AtLeastOnce)
            val second = r.mqtt.publishTracked(topic, "second".toReadBuffer(), Confirmed.AtLeastOnce)
            r.step()
            val first = r.packets().single()
            assertEquals(Retraction.TakenBack, second.takeBack())
            r.step()
            r.feed(V5.ack(PacketType.PubAck, r.publishId(first, "$topic"), 0))
            assertEquals(emptyList(), r.packets(), "the second is never written")
            assertEquals(1, r.replaysFromItsFile().count { "NotSentTakenBack" in it })
        }

    /** A request taken back by its handle while its question waits behind a full quota. */
    @Test
    fun aRequestTakenBackBeforeItWasWritten() =
        runTest {
            val r = RequestRig(this, again)
            r.rig.live(connAck = V5.connAck(SessionPresent.Absent, 1))
            val (_, first) = r.asked()
            val second = r.mqtt.requestTracked(r.topic, ClientRig.payload("second"), Confirmed.AtLeastOnce, RequestRig::text)
            r.rig.step()
            assertEquals(emptyList(), r.rig.packets(), "the server takes one message at a time")
            assertEquals(Retraction.TakenBack, second.takeBack())
            r.rig.step()
            r.ack(first)
            assertEquals(emptyList(), r.rig.packets(), "the second question is never written")
            assertEquals(1, r.rig.replaysFromItsFile().count { "NotSentTakenBack" in it })
        }

    /** The caller of a SUBSCRIBE leaves while no link has it, while a link waits for its CONNACK, and in the turn the CONNACK is read. */
    @Test
    fun aSubscriberThatLeftBeforeItsSubscribeWasWritten() {
        for (leaves in Leaves.entries) {
            runTest {
                val r = ClientRig(V5, this, again)
                r.start()
                val caller = backgroundScope.launch { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("left/#"), QoS.AtLeastOnce)) }
                r.step()
                if (leaves != Leaves.Offline) r.dial()
                caller.cancel()
                if (leaves != Leaves.WithTheConnAck) r.step()
                if (leaves == Leaves.Offline) r.dial()
                r.feed(V5.connAck(SessionPresent.Absent, 0xFFFF))
                assertEquals(emptyList(), r.packets(), "$leaves: nothing is written for it")
                val calls = r.replaysFromItsFile()
                // One given up offline never reached a machine: there is nothing to play.
                val withdrawn = if (leaves == Leaves.Offline) 0 else 1
                assertEquals(withdrawn, calls.count { "Withdrawn" in it }, "$leaves: $calls")
                assertEquals(withdrawn, calls.size, "$leaves: $calls")
            }
        }
    }

    private enum class Leaves { Offline, BeforeTheConnAck, WithTheConnAck }

    // ── what is never in a recording ────────────────────────────────────────────────────────────────────────────────

    private fun recorded(connect: Any): Recorder<FromStart> {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(VirtualClock(), BufferFactory.managed())
        val settings = MqttSettings.Default.withReplay(recorder, SentBytes.Keep)
        val client =
            when (connect) {
                is Mqtt5Connect -> Mqtt5(transport, connect, settings)
                else -> Mqtt(transport, connect as Mqtt311Connect, settings)
            }
        client.core.session.startOn(transport)
        val link = transport.open()
        if (connect is Mqtt5Connect) {
            val auth = (connect.properties.authentication as Authentication.Method).data as BinaryProperty.Present
            link.feed(
                RequestRig.connAck(
                    properties =
                        ConnAckProperties.None
                            .withAuthenticationMethod(TextProperty.Present("scram"))
                            .withAuthenticationData(auth),
                ),
            )
        }
        return recorder
    }

    @Test
    fun theUserNameThePasswordAndAuthenticationDataLeaveNoTrace() {
        assertNoSecretsRecorded(MqttProtocol.V311, listOf("ada-lovelace", "correct horse"), listOf("grace-hopper", "battery stapl")) {
            recorded(Mqtt311Connect("c").withCredentials(Mqtt311Credentials.UsernameAndPassword(it[0], it[1].toReadBuffer())))
        }
        assertNoSecretsRecorded(
            MqttProtocol.V5,
            listOf("ada-lovelace", "correct horse", "nonce-and-proof"),
            listOf("grace-hopper", "battery stapl", "other-and-proof"),
        ) {
            recorded(
                Mqtt5Connect("c")
                    .withCredentials(Mqtt5Credentials.UsernameAndPassword(it[0], it[1].toReadBuffer()))
                    .withProperties(
                        ConnectProperties.Default
                            .withSessionExpiry(Interval.seconds(60))
                            .withAuthentication(Authentication.Method("scram", BinaryProperty.Present(it[2].toReadBuffer()))),
                    ),
            )
        }
    }

    @Test
    fun aRecordingIsPlayedWithAnyPasswordOfItsLength() {
        fun connect(password: String) =
            Mqtt311Connect("c").withKeepAlive(KeepAlive.seconds(0)).withCredentials(
                Mqtt311Credentials.UsernameAndPassword("ada", password.toReadBuffer()),
            )
        val recorder = recorded(connect("correct horse"))
        val played = play(recorder.recording(), MqttProtocol(connect("xxxxxxxxxxxxx")))
        assertEquals(ReplayResult.Same, played.result, "$played")
        played.close()
        recorder.release()
    }

    @Test
    fun aClientThatDoesSomethingElseIsSeen() =
        runTest {
            val r = ClientRig(V5, this, again)
            r.live()
            backgroundScope.launch { r.mqtt.publish(topic, "one".toReadBuffer(), Confirmed.AtLeastOnce) }
            r.step()
            val other = play(r.recorder.recording(), MqttProtocol(Mqtt5Connect("another client"), again))
            assertFailsWith<AssertionError> { other.assertSameAsRecorded() }
            other.close()
        }
}
