package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a publish does while the client is offline, on virtual time, for 3.1.1 and 5.0 (owner decisions 2026-12-21):
 * a QoS 1/2 message is the queue's from the moment publish returns or suspends (its caller may reuse or free the buffer
 * at once), is sent when the client is online again and is not lost when its caller leaves; QoS 0 is never queued.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class OfflineQueueTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("offline/queue")

    private fun rig(
        scope: TestScope,
        settings: MqttSettings = MqttSettings.Default,
    ) = ClientRig(proto, scope, settings)

    /** A buffer the caller owns and will overwrite: [text] to read. */
    private fun callers(text: String): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate((text.length + 16).bytes)
        buffer.fill(text)
        return buffer
    }

    /** The caller reuses its buffer for something else. */
    private fun PlatformBuffer.overwrite(text: String) = fill(text)

    private fun PlatformBuffer.fill(text: String) {
        resetForWrite()
        val raw = text.encodeToByteArray()
        writeBytes(raw, 0, raw.size)
        resetForRead()
    }

    private fun hexOf(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    // ── the queue owns its bytes ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aQueuedPublishIsNotChangedByItsCallerReusingTheBuffer() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            r.mqtt.publishTracked(topic, mine, QOS1, Retain.NotRetained)
            mine.overwrite("XXXXXXXXXXX")
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("the-message")), "the message as it was published: $sent")
        }

    @Test
    fun aQueuedPublishWhoseCallerLeftIsNotChangedByItsCallerReusingTheBuffer() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            val job = backgroundScope.launch { r.mqtt.publish(topic, mine, QOS1) }
            r.step()
            job.cancel()
            r.step()
            mine.overwrite("XXXXXXXXXXX")
            r.reconnect()
            val sent = r.packets().single()
            assertTrue(sent.contains(hexOf("the-message")), "the message as it was published: $sent")
            r.feed(proto.ack(com.ditchoom.mqtt.PacketType.PubAck, r.publishId(sent, "offline/queue"), 0))
            assertEquals(0, r.mqtt.core.unsettled(), "its place went back")
        }

    @Test
    fun aQueuedQoS2PublishIsSentWhenTheClientIsOnlineAgainAlthoughItsCallerLeft() =
        runTest {
            val r = rig(this)
            r.start()
            val mine = callers("the-message")
            val job = backgroundScope.launch { r.mqtt.publish(topic, mine, QoS.ExactlyOnce) }
            r.step()
            job.cancel()
            r.step()
            r.reconnect()
            val sent = r.packets().single()
            assertEquals("34", sent.substring(0, 2), "a QoS 2 PUBLISH")
        }
}

class Mqtt311OfflineQueueTest : OfflineQueueTests<Unit>(V311)

class Mqtt5OfflineQueueTest : OfflineQueueTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
