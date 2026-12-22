package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * MQTT 5.0's session default, as the library makes CONNECT when the app chose nothing: the first connect of a client object
 * starts clean, each reconnect of it resumes; the Session Expiry Interval is 0xFFFFFFFF (does not expire) and an orderly
 * close tells the broker to forget (DISCONNECT with expiry 0). What the app chose always wins.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5SessionDefaultTests {
    private val cleanBit = 0b10

    private fun connectOf(link: com.ditchoom.sansio.testkit.MachineHarness): String = link.writtenHex()

    private fun flags(connect: String) = connect.substring(18, 20).toInt(16)

    /** The Session Expiry Interval property (0x11) leads the CONNECT properties: its 4 bytes as hex, or null. */
    private fun expiry(connect: String): String? = if (connect.substring(26, 28) == "11") connect.substring(28, 36) else null

    @Test
    fun theFirstConnectStartsCleanAndAsksForASessionThatDoesNotExpire() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.start()
            val link = r.transport.open()
            val connect = connectOf(link)
            assertTrue(flags(connect) and cleanBit != 0, "Clean Start expected: $connect")
            assertEquals("ffffffff", expiry(connect), connect)
        }

    @Test
    fun aReconnectOfTheSameClientResumes() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.start()
            r.reconnect(SessionPresent.Absent)
            r.link.lose()
            r.step()
            // The next dial: the link is lost, the client reconnects with the session it holds.
            advance(r)
            val connect = connectOf(r.transport.open())
            assertEquals(0, flags(connect) and cleanBit, "Clean Start = 0 expected: $connect")
            assertEquals("ffffffff", expiry(connect), connect)
        }

    @Test
    fun aFirstConnectThatNeverGotItsConnAckIsStillCleanTheNextTime() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.start()
            val first = r.transport.open()
            first.lose()
            r.step()
            advance(r)
            val connect = connectOf(r.transport.open())
            assertTrue(flags(connect) and cleanBit != 0, "no link was accepted yet, so still clean: $connect")
        }

    @Test
    fun closeSendsDisconnectWithSessionExpiryZero() =
        runTest {
            val r = ClientRig(V5, this, automatic = true)
            r.live()
            r.packets()
            r.mqtt.close()
            r.step()
            assertEquals(listOf("e00700051100000000"), r.packets())
        }

    @Test
    fun aSessionExpiryTheAppChoseIsSentAsChosenAndCloseKeepsItsSession() =
        runTest {
            val r = ClientRig(V5, this, start = SessionStart.Resume)
            r.start()
            val connect = connectOf(r.transport.open())
            assertEquals("00000e10", expiry(connect), connect)
        }

    @Test
    fun closeKeepsTheSessionWhenTheAppChoseASessionExpiry() =
        runTest {
            val r = ClientRig(V5, this, start = SessionStart.Resume)
            r.live()
            r.packets()
            r.mqtt.close()
            r.step()
            assertEquals(listOf("e000"), r.packets())
        }

    private fun advance(r: ClientRig<*>) {
        // The reconnect plan waits a backoff on the virtual clock.
        r.clock.advance(60_000_000_000)
        r.step()
    }
}
