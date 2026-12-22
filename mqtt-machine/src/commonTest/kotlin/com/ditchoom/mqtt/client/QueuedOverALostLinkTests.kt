package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A message that waits behind a busy handler when its link is lost: handled once, whoever sends it again. */
abstract class QueuedOverALostLinkTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private fun hex(text: String) = text.encodeToByteArray().joinToString("") { it.toInt().toString(16) }

    /** The broker sends a QoS 2 message again (DUP), and the client answers that from its record: the first copy is the one to handle. */
    @Test
    fun aQueuedQos2MessageIsHandledOnce() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val busy = CompletableDeferred<Unit>()
            val got = ArrayList<String>()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QoS.ExactlyOnce))
            backgroundScope.launch {
                sub.readEach {
                    got += it.payload.hex()
                    if (got.size == 1) busy.await()
                }
            }
            r.step()
            r.publishIn(q2(1), "t", "a")
            r.publishIn(q2(2), "t", "b")
            r.link.lose()
            r.step()
            busy.complete(Unit)
            r.step()
            r.clock.advance(1_000_000_000)
            r.reconnect(SessionPresent.Present)
            r.publishIn(q2(1).redelivered(), "t", "a")
            r.publishIn(q2(2).redelivered(), "t", "b")
            assertEquals(listOf(hex("a"), hex("b")), got)
            assertEquals(listOf(r.ack(PacketType.PubRec, 1), r.ack(PacketType.PubRec, 2)), r.packets())
        }

    /** The broker's second copy of a QoS 1 message is a delivery of its own, so the queued first one is not handled as well. */
    @Test
    fun aQueuedQos1MessageIsHandledFromTheSecondCopy() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val busy = CompletableDeferred<Unit>()
            val got = ArrayList<String>()
            val sub = r.subscribed(MqttSubscribe(TopicFilter.of("t"), QoS.AtLeastOnce))
            backgroundScope.launch {
                sub.readEach {
                    got += it.payload.hex()
                    if (got.size == 1) busy.await()
                }
            }
            r.step()
            r.publishIn(q1(1), "t", "a")
            r.publishIn(q1(2), "t", "b")
            r.link.lose()
            r.step()
            busy.complete(Unit)
            r.step()
            r.clock.advance(1_000_000_000)
            r.reconnect(SessionPresent.Present)
            r.publishIn(q1(1).redelivered(), "t", "a")
            r.publishIn(q1(2).redelivered(), "t", "b")
            assertEquals(listOf(hex("a"), hex("a"), hex("b")), got)
        }
}

class QueuedOverALostLink311Test : QueuedOverALostLinkTests<Unit>(V311)

class QueuedOverALostLink5Test : QueuedOverALostLinkTests<DisconnectReason>(V5)
