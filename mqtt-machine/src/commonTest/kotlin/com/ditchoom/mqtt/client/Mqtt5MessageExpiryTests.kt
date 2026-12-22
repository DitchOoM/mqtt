package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.PublishProperties
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * MQTT 5 Message Expiry Interval (§3.3.2.3.3) on a message that waits in the queue: one that waited past its interval is dropped
 * and reported as not sent, expired; one that waited less is written with what is left, rounded up to whole seconds. Virtual
 * time. 3.1.1 has no expiry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt5MessageExpiryTests {
    private val topic = TopicName.of("expiry/t")

    private fun expiring(seconds: Long) = PublishProperties.None.withMessageExpiry(Interval.seconds(seconds))

    private fun seconds(n: Long) = n * 1_000_000_000L

    private suspend fun ClientRig<*>.publishExpiring(
        seconds: Long,
        until: Milestone = PublishState.Queued,
    ) = (mqtt as Mqtt5).publish(topic, payload("expiring"), QoS.AtLeastOnce, Retain.NotRetained, until, expiring(seconds))

    private fun ClientRig<*>.waitFor(nanos: Long) {
        clock.advance(nanos)
        step()
    }

    @Test
    fun aMessageThatWaitedPastItsIntervalIsDroppedAndReportedAsNotSentExpired() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            val answer = backgroundScope.launchAnswer { r.publishExpiring(10, PublishState.Acked) }
            r.step()
            assertTrue(r.mqtt.core.queuedBytes() > 0)
            r.waitFor(seconds(11))
            r.reconnect()
            val failure = answer().fold({ fail("expired: $it") }, { it })
            assertSame(MessageExpired, assertIs<PublishNotSent>(failure).why)
            assertEquals(emptyList(), r.packets(), "nothing was written for it")
            assertEquals(0, r.mqtt.core.queuedBytes(), "its bytes are free")
            assertEquals(0, r.mqtt.core.unsettled(), "and its place")
        }

    @Test
    fun aMessageThatWaitedLessIsWrittenWithTheTimeThatIsLeft() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            r.publishExpiring(10)
            r.waitFor(seconds(4))
            r.reconnect(SessionPresent.Absent)
            val sent = r.packets().single()
            assertTrue(sent.contains("0200000006"), "6 of its 10 seconds are left: $sent")
        }

    @Test
    fun theTimeLeftIsRoundedUpToWholeSeconds() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            r.publishExpiring(10)
            r.waitFor(3_500_000_000L)
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains("0200000007"), "6.5 seconds left is sent as 7: $sent")
        }

    @Test
    fun aMessageWrittenAtOnceCarriesItsWholeInterval() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            r.publishExpiring(10)
            val sent = r.packets().single()
            assertTrue(sent.contains("020000000a"), sent)
        }

    @Test
    fun aMessageWhoseIntervalEndsExactlyWhenItWouldBeWrittenIsExpired() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            val answer = backgroundScope.launchAnswer { r.publishExpiring(10, PublishState.Acked) }
            r.step()
            r.waitFor(seconds(10))
            r.reconnect()
            assertSame(MessageExpired, assertIs<PublishNotSent>(answer().fold({ fail("expired: $it") }, { it })).why)
        }

    @Test
    fun anExpiredMessageDoesNotHoldUpTheOnesBehindIt() =
        runTest {
            val r = ClientRig(V5, this)
            r.start()
            val expired = backgroundScope.launchAnswer { r.publishExpiring(2, PublishState.Acked) }
            r.step()
            val lasting = backgroundScope.launchAnswer { r.publishExpiring(100, PublishState.Acked) }
            r.step()
            r.waitFor(seconds(5))
            r.reconnect()
            val sent = r.packets().single()
            assertEquals("32", sent.substring(0, 2))
            r.feed(V5.ack(PacketType.PubAck, r.publishId(sent, "expiry/t").let { it }, 0))
            assertIs<PublishNotSent>(expired().fold({ fail("expired: $it") }, { it }))
            lasting().fold({ assertSame(PublishState.Acked, it.milestone) }, { fail("sent: $it") })
        }
}
