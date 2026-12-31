package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.outcome.End
import com.ditchoom.sansio.SessionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The connection state tells a kept session from a lost one (Session Present), for 3.1.1 and 5.0. A subscription tells nothing. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ConnectionStateTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun sessionOf(state: MqttConnection): BrokerSession = assertIs<MqttConnection.Connected>(state).session

    @Test
    fun noLinkIsNotConnected() =
        runTest {
            val r = ClientRig(proto, this, start = SessionStart.Resume)
            r.start()
            assertEquals(MqttConnection.NotConnected, r.mqtt.connection.value)
        }

    @Test
    fun aLostSessionIsFreshAndTheNextLinkThatKeepsItIsKept() =
        runTest {
            val r = ClientRig(proto, this, start = SessionStart.Resume)
            r.live(SessionPresent.Absent)
            assertEquals(BrokerSession.Fresh, sessionOf(r.mqtt.connection.value))
            r.link.lose()
            r.step()
            assertEquals(MqttConnection.NotConnected, r.mqtt.connection.value)
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            assertEquals(BrokerSession.Kept, sessionOf(r.mqtt.connection.value))
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            assertEquals(BrokerSession.Fresh, sessionOf(r.mqtt.connection.value))
        }
}

class Mqtt311ConnectionStateTest : ConnectionStateTests<Unit>(V311) {
    @Test
    fun a311ConnectionCarriesNoExpiry() =
        runTest {
            val r = ClientRig(V311, this, start = SessionStart.Resume)
            r.live()
            assertIs<MqttConnection.Connected311>(r.mqtt.connection.value)
        }
}

class Mqtt5ConnectionStateTest : ConnectionStateTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5) {
    /** What a 5.0 client's own state says, with no cast: there is no 3.1.1 case to look at. */
    private fun expiryOf(mqtt: Mqtt<*>): SessionExpiry =
        when (val now = assertIs<Mqtt5<*>>(mqtt).connection.value) {
            MqttConnection.NotConnected -> throw AssertionError("not connected")
            is MqttConnection.Connected5 -> now.expiry
        }

    @Test
    fun theExpiryIsWhatConnectAskedForWhenTheConnAckSaysNothing() =
        runTest {
            val r = ClientRig(V5, this, start = SessionStart.Resume)
            r.live()
            assertEquals(SessionExpiry.After(3600), expiryOf(r.mqtt))
        }

    @Test
    fun aLowerExpiryInTheConnAckWins() =
        runTest {
            val r = ClientRig(V5, this, start = SessionStart.Resume)
            r.start()
            val ack =
                bytes {
                    Mqtt5ConnAck(
                        SessionPresent.Absent,
                        com.ditchoom.mqtt.v5.ReasonCode.Success,
                        ConnAckProperties.None.withSessionExpiry(Interval.seconds(60)),
                    ).encodeInto(it)
                }
            r.reconnect(SessionPresent.Absent, ack)
            assertEquals(SessionExpiry.After(60), expiryOf(r.mqtt))
        }

    @Test
    fun theDefaultAsksForASessionThatDoesNotExpire() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.live()
            assertEquals(SessionExpiry.DoesNotExpire, expiryOf(r.mqtt))
        }

    /** 5.0 section 3.1.4 and [MQTT-3.1.4-3]: a second client with this client's id takes the session; the server says so before it closes. */
    @Test
    fun aSecondClientWithTheSameIdShowsAsTheReasonOfTheLostLink() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.live()
            r.feed(V5.disconnect(ReasonCode.SessionTakenOver))
            val last = assertIs<SessionState.Waiting>(r.mqtt.state.value).last
            assertEquals(ReasonCode.SessionTakenOver, assertIs<End.PeerClosed>(last).code)
        }
}
