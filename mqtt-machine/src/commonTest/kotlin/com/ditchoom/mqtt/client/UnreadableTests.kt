package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A message that does not decode does not end its subscription: it is handed to `unreadable` with a managed copy of at most 64 KB (and
 * the full size), counted when nobody takes it, and acknowledged like any other message so the broker does not send it again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class UnreadableTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = TopicFilter.of("u/#")

    private fun com.ditchoom.buffer.ReadBuffer.text(): String = readText(remaining(), Charset.UTF8)

    private fun decode(payload: com.ditchoom.buffer.ReadBuffer): String {
        val text = payload.text()
        require(text.startsWith("ok")) { "not a message" }
        return text
    }

    @Test
    fun aSubscriptionGoesOnAfterAnUnreadableMessageAndAcknowledgesIt() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            val good = ArrayList<String>()
            val bad = ArrayList<Unreadable>()
            backgroundScope.launch { sub.readEach({ decode(it) }, { bad += it }) { good += it } }
            r.publishIn(q1(1), "u/a", "ok-one")
            r.publishIn(q1(2), "u/a", "garbage")
            r.publishIn(q1(3), "u/a", "ok-two")
            assertEquals(listOf("ok-one", "ok-two"), good)
            val one = bad.single()
            assertIs<UndecodablePayload>(one.why)
            assertEquals("garbage", one.bytes.text())
            assertEquals(7, one.size)
            assertEquals(3, r.packets().count { it.startsWith("40") }, "the unreadable one is acknowledged too")
        }

    @Test
    fun anUnreadableMessageIsCountedWhenNobodyTakesIt() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            backgroundScope.launch { sub.readEach({ decode(it) }) { } }
            r.publishIn(q1(1), "u/a", "garbage")
            r.publishIn(q1(2), "u/a", "worse")
            assertEquals(2L, sub.unreadable)
        }

    @Test
    fun theCopyIsCappedAndSaysTheFullSize() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            val bad = ArrayList<Unreadable>()
            backgroundScope.launch { sub.readEach({ decode(it) }, { bad += it }) { } }
            r.publishIn(q1(1), "u/a", "x".repeat(70_000))
            val one = bad.single()
            assertEquals(Unreadable.CAP, one.bytes.remaining())
            assertEquals(70_000, one.size)
            assertTrue(!one.toString().contains("xxx"), "toString never prints the content")
            assertEquals(PacketType.PubAck.nibble, r.packets().single().substring(0, 1).toInt(16))
        }
}

class Mqtt311UnreadableTest : UnreadableTests<Unit>(V311)

class Mqtt5UnreadableTest : UnreadableTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
