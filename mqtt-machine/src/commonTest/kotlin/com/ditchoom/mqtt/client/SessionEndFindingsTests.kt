package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ScopeEnd
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What the end of one link must not carry into the next, and how a goodbye and a redial are bounded. Each case is a held clock and
 * a scripted link: milliseconds, no broker. They guard the findings "the last packet of the old session is replayed on reconnect",
 * "a goodbye is cut before it is written", "the wait for the server's close has no bound" and "a clean end redials at once".
 */
@OptIn(ExperimentalCoroutinesApi::class, EngineApi::class)
abstract class SessionEndFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    @Test
    fun theLastMessageOfALostLinkIsNotDeliveredAgainOnTheNextOne() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t/#"), QOS1))
            val seen = ArrayList<String>()
            backgroundScope.launch { sub.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            r.publishIn(q1(7), "t/a", "once")
            assertEquals(listOf("once"), seen)
            assertEquals(listOf(r.ack(PacketType.PubAck, 7)), r.packets())
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Present)
            r.step()
            assertEquals(listOf("once"), seen, "the old link's last packet reached the handler again")
            val after = r.packets()
            assertTrue(after.none { it.startsWith("40") }, "a PUBACK for the old link went out on the new one: $after")
        }

    @Test
    fun theGoodbyeIsOnTheWireBeforeTheLinkIsCutAndTheWaitForTheServerIsBounded() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val ended = backgroundScope.launchAnswer { r.owned.endGracefully(ScopeEnd.BlockReturned, 5.seconds) }
            r.step()
            val written = r.link.writtenHex()
            assertTrue(written.contains("e0"), "no DISCONNECT was written: $written")
            assertTrue(written.contains("Finished"), "our stream does not end after DISCONNECT: $written")
            assertFalse(r.link.isEnded, "the link was cut right after the write: the server may not have read DISCONNECT")
            r.link.advance(4_999_000_000)
            r.step()
            assertFalse(r.link.isEnded, "cut before the limit")
            r.link.advance(1_000_000)
            r.step()
            assertTrue(r.link.isEnded, "a server that never closes holds the end for ever")
            r.step()
            runCatching { ended() }.onFailure { throw AssertionError("the end did not return within its limit", it) }
            assertNotNull(r.closed)
        }

    @Test
    fun aLinkTheServerEndsCleanlyIsNotRedialledAtOnce() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val before = r.transport.dials
            r.link.finish()
            r.step()
            assertEquals(before, r.transport.dials, "redialled in the same instant the server ended the link")
            r.clock.advance(100_000_000)
            r.step()
            assertEquals(before, r.transport.dials, "redialled within 100 ms: no pace")
        }
}

class Mqtt311SessionEndFindingsTests : SessionEndFindingsTests<Unit>(V311)

class Mqtt5SessionEndFindingsTests : SessionEndFindingsTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
