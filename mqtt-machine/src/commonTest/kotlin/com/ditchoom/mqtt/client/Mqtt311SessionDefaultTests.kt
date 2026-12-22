package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * MQTT 3.1.1's session default, which has only the Clean Session flag: Clean Session = 0 from the first connect (the first outage
 * keeps the session), a session present on a first link is what an earlier process left and is wiped before anything of it
 * is read, and close() makes the broker forget with one short clean connection. What the app chose always wins.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt311SessionDefaultTests {
    private val cleanBit = 0b10
    private val seen = ArrayList<Observed>()
    private val told = CompletableDeferred<Unit>()

    // The observer is called on its own delivery job, so the tests wait for it to be handed the one MqttSessionForgotten.
    private val observer =
        Observer {
            seen += it
            if (it is MqttSessionForgotten) told.complete(Unit)
        }

    private suspend fun awaitForgotten(): List<MqttSessionForgotten> {
        withContext(Dispatchers.Default) { told.await() }
        return forgotten()
    }

    private fun flags(connect: String) = connect.substring(18, 20).toInt(16)

    private fun settings() = MqttSettings.Default.withObserver(observer)

    private fun forgotten(): List<MqttSessionForgotten> = seen.filterIsInstance<MqttSessionForgotten>()

    @Test
    fun theFirstConnectAsksForAKeptSession() =
        runTest {
            val r = ClientRig(V311, this, settings(), automatic = true)
            r.start()
            val connect = r.transport.open().writtenHex()
            assertEquals(0, flags(connect) and cleanBit, "Clean Session = 0 expected: $connect")
        }

    @Test
    fun aSessionPresentOnTheFirstLinkIsWipedByACleanConnectThenKeptAgain() =
        runTest {
            val r = ClientRig(V311, this, settings(), automatic = true)
            r.start()
            val first = r.transport.open()
            first.writtenHex()
            first.feed(V311.connAck(SessionPresent.Present, 0xFFFF))
            r.step()
            assertEquals("e000", first.writtenHex().replace(Regex("\\|[A-Za-z]+\\|"), ""), "DISCONNECT only")
            r.clock.advance(60_000_000_000)
            r.step()
            val wipe = r.transport.open()
            assertTrue(flags(wipe.writtenHex()) and cleanBit != 0, "the wipe is a clean connect")
            wipe.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
            r.step()
            assertEquals(MqttConnection.NotConnected, r.mqtt.connection.value, "the clean link is replaced, never used")
            r.clock.advance(60_000_000_000)
            r.step()
            val kept = r.transport.open()
            assertEquals(0, flags(kept.writtenHex()) and cleanBit, "and the session is kept from here")
            kept.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
            r.step()
            assertEquals(BrokerSession.Fresh, assertIs<MqttConnection.Connected>(r.mqtt.connection.value).session)
        }

    @Test
    fun messagesOfTheOldSessionAreNeitherDeliveredNorAcknowledgedBeforeTheWipe() =
        runTest {
            val r = ClientRig(V311, this, settings(), automatic = true)
            r.start()
            val sub = backgroundScope.launchAnswer { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("t/#"), QoS.AtLeastOnce)) }
            r.step()
            val link = r.transport.open()
            link.writtenHex()
            // The CONNACK and a queued PUBLISH of the old session arrive together.
            val chunk =
                bytes {
                    it.write(V311.connAck(SessionPresent.Present, 0xFFFF))
                    it.write(V311.publish(Delivery.atLeastOnce(PacketId.of(7)), "t/a", "old"))
                }
            link.feed(chunk)
            r.step()
            val written = link.writtenHex()
            assertTrue(!written.contains("4002"), "no PUBACK: $written")
            assertEquals(0L, r.mqtt.unmatched)
            assertSame(null, runCatching { sub() }.getOrNull(), "the subscribe never got an answer on this link")
        }

    @Test
    fun closeSaysDisconnectThenMakesTheBrokerForgetWithACleanConnectAndTellsTheObserver() =
        runTest {
            val r = ClientRig(V311, this, settings(), automatic = true)
            r.live()
            r.packets()
            r.mqtt.close()
            r.step()
            assertEquals(listOf("e000"), r.packets())
            r.link.finish()
            r.step()
            val forget = r.transport.open()
            assertTrue(flags(forget.writtenHex()) and cleanBit != 0, "the second connection is clean")
            forget.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
            r.step()
            assertEquals("e000", forget.writtenHex().replace(Regex("\\|[A-Za-z]+\\|"), ""))
            forget.finish()
            r.step()
            assertEquals(ForgetOutcome.Told, awaitForgotten().single().outcome)
        }

    @Test
    fun closeDoesNotDialAgainWhenTheLinkWasAlreadyGone() =
        runTest {
            val r = ClientRig(V311, this, settings(), automatic = true)
            r.live()
            r.link.lose()
            r.step()
            r.mqtt.close()
            r.step()
            assertEquals(ForgetOutcome.NotTold, awaitForgotten().single().outcome)
            assertEquals(1, r.transport.dials, "nothing dialled for it")
        }

    @Test
    fun aSessionStartTheAppChoseTurnsAllOfItOff() =
        runTest {
            val r = ClientRig(V311, this, settings(), start = SessionStart.Resume)
            r.live()
            r.packets()
            r.mqtt.close()
            r.step()
            assertEquals(listOf("e000"), r.packets())
            r.link.finish()
            r.step()
            assertEquals(emptyList(), forgotten())
            assertEquals(1, r.transport.dials)
        }
}
