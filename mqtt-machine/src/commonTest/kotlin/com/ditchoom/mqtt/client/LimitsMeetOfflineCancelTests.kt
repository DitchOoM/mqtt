@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.Availability
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Where the server's CONNACK limits (checked when a call is placed with a link up, and again against the link a queued or
 * resent call is written on) meet the offline-cancel rule (a call its caller left is not written): a subscription withdrawn
 * offline is never reported as refused by a limit, and a queued publish a new link's limits refuse gives its place back
 * exactly once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LimitsMeetOfflineCancelTests {
    private val none = ConnAckProperties.None
    private val topic = TopicName.of("t/a")

    private fun connAck(properties: ConnAckProperties): ReadBuffer =
        bytes { Mqtt5ConnAck(SessionPresent.Absent, ReasonCode.Success, properties).encodeInto(it) }

    private fun onePlace() = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1))

    @Test
    fun aWildcardSubscribeWithdrawnOfflineIsNotRefusedByTheLimitOfTheNextLink() =
        runTest {
            val r = ClientRig(V5, this, onePlace())
            r.start()
            var outcome: Result<*>? = null
            val job = backgroundScope.launch { outcome = runCatching { r.mqtt.core.subscribe(MqttSubscribe(TopicFilter.of("a/#"), QOS1)) } }
            r.step()
            job.cancel()
            r.step()
            r.reconnect(SessionPresent.Absent, connAck(none.withWildcardSubscriptions(Availability.NotAvailable)))
            assertEquals(emptyList(), r.packets(), "withdrawn: nothing is written for it")
            assertEquals(0, r.mqtt.core.unsettled(), "its place went back")
            // The place is free exactly once: one call fits, a second would not have a place if it had been released twice.
            backgroundScope.launch { r.mqtt.publish(topic, payload("x"), Confirmed.AtLeastOnce) }
            r.step()
            val sent = r.packets().single()
            r.feed(V5.ack(PacketType.PubAck, r.publishId(sent, "t/a"), 0))
            assertEquals(0, r.mqtt.core.unsettled())
            assertEquals(true, job.isCancelled)
            // The cancelled caller left: what it saw is its own cancellation, never the limit of a link it was never written on.
            assertIs<kotlinx.coroutines.CancellationException>(outcome!!.exceptionOrNull())
        }

    @Test
    fun aQueuedPublishTheNewLinkRefusesGivesItsPlaceBackExactlyOnce() =
        runTest {
            val r = ClientRig(V5, this, onePlace())
            r.start()
            val handle =
                backgroundScope.launchAnswer {
                    r.mqtt.publishTracked(
                        topic,
                        payload("two"),
                        Confirmed.ExactlyOnce,
                        Retain.NotRetained,
                    )
                }
            r.step()
            r.reconnect(SessionPresent.Absent, connAck(none.withMaximumQoS(QoS.AtLeastOnce)))
            val failed = assertIs<PublishState.Ended.Failed>(handle().state.value)
            assertIs<QosAboveServerMaximum>(assertIs<PublishResult.NotSent>(failed.result).why)
            assertEquals(0, r.mqtt.core.unsettled(), "its place went back")
            backgroundScope.launch { r.mqtt.publish(topic, payload("one"), Confirmed.AtLeastOnce) }
            r.step()
            val sent = r.packets().single()
            r.feed(V5.ack(PacketType.PubAck, r.publishId(sent, "t/a"), 0))
            assertEquals(0, r.mqtt.core.unsettled(), "and it was given back once, not twice")
        }
}
