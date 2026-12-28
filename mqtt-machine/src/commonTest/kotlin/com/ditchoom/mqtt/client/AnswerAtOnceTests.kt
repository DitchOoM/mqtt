package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.UnfinishedWhy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The server broke a rule of 5.0: nothing it sends after that is read, so nothing can change what the callers are told. They are told
 * at once, while the DISCONNECT with the reason (section 4.13) still leaves on the old link.
 */
@OptIn(ExperimentalCoroutinesApi::class, EngineApi::class)
class AnswerAtOnceTests {
    private fun malformed() =
        bytes {
            it.writeByte(0)
            it.writeByte(0)
        }

    private val goodbye = V5.disconnect(ReasonCode.MalformedPacket).hex()

    private suspend fun ClientRig<DisconnectReason>.send(topic: String) =
        mqtt.publish(TopicName.of(topic), ClientRig.payload("x"), Confirmed.AtLeastOnce)

    private fun TestScope.rig(reconnect: Reconnect) = ClientRig(V5, this, MqttSettings.Default.withReconnect(reconnect), automatic = true)

    @Test
    fun everyCallerIsAnsweredWhenTheRuleIsBrokenNotWhenTheLinkHasEnded() =
        runTest {
            val r = rig(MqttReconnect.Default)
            r.live(connAck = V5.connAck(SessionPresent.Absent, 1))
            val written = backgroundScope.launchAnswer { r.send("t/a") }
            val queued = backgroundScope.launchAnswer { r.send("t/b") }
            r.step()
            val subscribed = backgroundScope.launchAnswer { r.mqtt.subscribe(TopicFilter.of("t/#"), QoS.AtLeastOnce) { } }
            r.step()
            r.packets()
            r.feed(malformed())

            assertIs<MalformedPacket>(assertIs<PublishResult.SentNoAck>(written()).why)
            assertIs<MalformedPacket>(assertIs<PublishResult.NotSent>(queued()).why)
            assertIs<SubscribeResult.NotSubscribed>(subscribed())
            assertIs<MalformedPacket>(assertIs<SessionState.Closed>(r.mqtt.state.value).last)
            assertEquals(MqttConnection.NotConnected, r.mqtt.connection.value)

            assertFalse(r.link.isEnded, "the goodbye goes on behind it")
            assertEquals(listOf(goodbye), r.packets())
            assertEquals(null, r.closed, "and the client's owner still holds the link")
            r.link.finish()
            r.step()
            assertIs<MalformedPacket>(r.closed?.last)
        }

    /** The server neither reads nor closes: the callers have their answer, and the link is cut at the close limit. */
    @Test
    fun aServerThatNeverClosesHoldsTheLinkNoLongerThanTheCloseLimit() =
        runTest {
            val r = rig(MqttReconnect.Default)
            r.live()
            r.feed(malformed())
            assertIs<SessionState.Closed>(r.mqtt.state.value)
            r.transport.advance(MqttSettings.Default.closeWithin.inWholeNanoseconds - 1)
            r.step()
            assertFalse(r.link.isEnded)
            r.transport.advance(1)
            r.step()
            assertTrue(r.link.isEnded)
            assertIs<MalformedPacket>(r.closed?.last)
        }

    /** An immediate end of the owner does not wait for the goodbye either. */
    @Test
    fun anImmediateEndCutsTheGoodbye() =
        runTest {
            val r = rig(MqttReconnect.Default)
            r.live()
            r.feed(malformed())
            val _ = r.owned.endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
            r.step()
            assertTrue(r.closed != null, "the client is over, its link still open at the server's side")
            assertIs<MalformedPacket>(assertIs<SessionState.Closed>(r.mqtt.state.value).last)
        }

    /** A plan of the app's that dials again after a broken rule: the publish waits for the next link, as after any lost one, and is resent. */
    @Test
    fun aPlanThatDialsAgainKeepsTheCallersAndDoesNotWaitForTheOldLink() =
        runTest {
            val r = rig(Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) })
            r.live()
            var answered = false
            val published =
                backgroundScope.launchAnswer {
                    r.send("t/a").also { answered = true }
                }
            r.step()
            val id = r.publishId(r.packets().single(), "t/a")
            r.feed(malformed())
            val old = r.link
            assertFalse(answered)
            r.clock.advance(1)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertFalse(old.isEnded)
            assertEquals(id, r.publishId(r.packets().single(), "t/a"), "sent again on the next link")
            old.finish()
            r.step()
            r.feed(V5.ack(PacketType.PubAck, id, 0))
            assertIs<PublishResult.Acked>(published())
            assertIs<MqttConnection.Connected5>(r.mqtt.connection.value)
        }
}
