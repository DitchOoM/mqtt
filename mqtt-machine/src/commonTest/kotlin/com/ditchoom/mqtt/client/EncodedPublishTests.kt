@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.mqtt.v5.MaximumPacketSize
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `publish(topic, value, codec, ...)`: the client encodes into its own memory. A size the codec cannot state exactly starts at a guess and grows
 * until the value fits, up to the server's Maximum Packet Size; a codec that throws is a NotSent, never an exception; nothing is left behind.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EncodedPublishTests {
    private val topic = TopicName.of("t/a")

    /** A text whose size it does not know: the guess is 16 bytes, the text is as long as it is. */
    private object Guessing : Encoder<String> {
        override fun wireSize(
            value: String,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(16.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: String,
            context: EncodeContext,
        ) {
            for (c in value) buffer.writeByte(c.code.toByte())
        }
    }

    private object Throwing : Encoder<String> {
        override fun wireSize(
            value: String,
            context: EncodeContext,
        ): WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: String,
            context: EncodeContext,
        ): Unit = throw IllegalStateException("cannot encode")
    }

    private fun connAck(properties: ConnAckProperties): com.ditchoom.buffer.ReadBuffer =
        bytes { Mqtt5ConnAck(SessionPresent.Absent, ReasonCode.Success, properties).encodeInto(it) }

    private fun TestScope.rig(
        audit: AuditedMemory,
        properties: ConnAckProperties = ConnAckProperties.None,
    ): ClientRig<com.ditchoom.mqtt.v5.DisconnectReason> {
        val r = ClientRig(V5, this, memory = audit)
        r.live(connAck = connAck(properties))
        return r
    }

    /** The queue keeps one message's memory for the next publish (pooled); nothing more, and all of it goes back with the client. */
    private fun TestScope.assertGivenBackWhenTheClientEnds(
        r: ClientRig<com.ditchoom.mqtt.v5.DisconnectReason>,
        audit: AuditedMemory,
        before: Int,
    ) {
        assertTrue(audit.live <= before + 1, "at most the pooled message memory is kept: $audit")
        r.mqtt.close()
        r.step()
        r.link.finish()
        r.step()
        assertEquals(0, audit.live, "everything is given back when the client ends: ${audit.describe()}")
    }

    @Test
    fun aValueLargerThanTheGuessIsSentWhole() =
        runTest {
            val audit = AuditedMemory(BufferFactory.managed())
            val r = rig(audit)
            val text = "x".repeat(3000)
            val sent = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, text, Guessing) }
            r.step()
            assertSame(Qos0PublishResult.Sent, sent())
            val packet = r.packets().single()
            assertTrue(packet.contains(text.map { it.code.toString(16) }.joinToString("").take(200)), "the whole text, not a cut")
            assertTrue(packet.length / 2 >= 3000, "${packet.length / 2} bytes")
        }

    @Test
    fun aValueAboveTheServersMaximumPacketSizeIsNotSentAndLeavesNoMemoryBehind() =
        runTest {
            val audit = AuditedMemory(BufferFactory.managed())
            val r = rig(audit, ConnAckProperties.None.withMaximumPacketSize(MaximumPacketSize.bytes(100)))
            val before = audit.live
            val sent = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, "x".repeat(5000), Guessing) }
            r.step()
            val failure = assertIs<Qos0PublishResult.NotSent>(sent()).why
            assertIs<EncodingAboveServerMaximum>(failure)
            assertEquals(100L, failure.maximum)
            assertEquals(emptyList(), r.packets(), "nothing was written")
            assertGivenBackWhenTheClientEnds(r, audit, before)
        }

    @Test
    fun aCodecThatThrowsIsANotSentWithItsOwnReasonAndLeavesNoMemoryBehind() =
        runTest {
            val audit = AuditedMemory(BufferFactory.managed())
            val r = rig(audit)
            val before = audit.live
            val sent = backgroundScope.launchAnswer { r.mqtt.publishAtMostOnce(topic, "x", Throwing) }
            r.step()
            val failure = assertIs<Qos0PublishResult.NotSent>(sent()).why
            assertIs<EncodingFailed>(failure)
            assertGivenBackWhenTheClientEnds(r, audit, before)
        }
}
