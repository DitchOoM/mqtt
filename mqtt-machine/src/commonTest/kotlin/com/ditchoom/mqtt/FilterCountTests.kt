package com.ditchoom.mqtt

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readString
import com.ditchoom.mqtt.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.ClientRig.Companion.payload
import com.ditchoom.mqtt.ClientRig.Companion.q1
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.machine.Proto
import com.ditchoom.mqtt.machine.V311
import com.ditchoom.mqtt.machine.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Local readers of one broker filter (M11). The broker holds one subscription per exact filter string, so the client
 * counts readers per filter: only the first sends SUBSCRIBE, only the last sends UNSUBSCRIBE.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class FilterCountTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = TopicFilter.of("a/b")

    private fun ClientRig<C>.subscribes(): List<String> = packets().filter { it.startsWith("82") }

    @Test
    fun oneOfTwoReadersLeavingKeepsTheOtherSubscribedAtTheBroker() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val a = r.subscribed(MqttSubscribe(filter, QOS1))
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            // Whatever the client sent for the second reader, the broker answers it.
            for (sub in r.subscribes()) r.feed(proto.subAck(r.listId(sub), QOS1))
            val b = second().fold({ it }, { error("refused: $it") })
            val seen = ArrayList<String>()
            backgroundScope.launch { b.readEach { seen += it.payload.readString(it.payload.remaining(), Charset.UTF8) } }
            r.step()

            val left = backgroundScope.launchAnswer { a.unsubscribe() }
            r.step()
            assertEquals(emptyList(), r.packets(), "a still has a reader here: no UNSUBSCRIBE may reach the broker (F7)")
            left().fold({ }, { error("unsubscribe failed: $it") })

            r.publishIn(q1(5), "a/b", "still here")
            assertEquals(listOf("still here"), seen)
            assertEquals(listOf(r.ack(PacketType.PubAck, 5)), r.packets())
        }

    @Test
    fun onlyTheFirstReaderSendsSubscribeAndOnlyTheLastSendsUnsubscribe() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val a = r.subscribed(MqttSubscribe(filter, QOS1))
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            assertEquals(emptyList(), r.packets(), "the second reader of a held filter sends nothing")
            val b = second().fold({ it }, { error("refused: $it") })

            val leftA = backgroundScope.launchAnswer { a.unsubscribe() }
            r.step()
            assertEquals(emptyList(), r.packets())
            leftA().fold({ }, { error("unsubscribe failed: $it") })

            val leftB = backgroundScope.launchAnswer { b.unsubscribe() }
            r.step()
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "the last reader sends UNSUBSCRIBE")
            r.feed(proto.unsubAck(r.listId(unsub)))
            leftB().fold({ }, { error("unsubscribe failed: $it") })
        }

    @Test
    fun aReaderOfAnotherFilterIsItsOwnBrokerSubscription() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.subscribed(MqttSubscribe(filter, QOS1))
            val other = r.subscribed(MqttSubscribe(TopicFilter.of("a/c"), QOS1))
            val left = backgroundScope.launchAnswer { other.unsubscribe() }
            r.step()
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2))
            r.feed(proto.unsubAck(r.listId(unsub)))
            left().fold({ }, { error("unsubscribe failed: $it") })
        }

    @Test
    fun theHighestQosAskedWinsAndALowerOneLeavingKeepsIt() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val low = r.subscribed(MqttSubscribe(filter, QoS.AtMostOnce))
            // A reader asking for more than the broker holds raises the broker's subscription: one more SUBSCRIBE.
            val high = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QoS.ExactlyOnce)) }
            r.step()
            val raise = r.subscribes().single()
            r.feed(proto.subAck(r.listId(raise), QoS.ExactlyOnce))
            val two = high().fold({ it }, { error("refused: $it") })
            // The lower reader leaving changes nothing at the broker: the higher grant stays.
            val left = backgroundScope.launchAnswer { low.unsubscribe() }
            r.step()
            assertEquals(emptyList(), r.packets())
            left().fold({ }, { error("unsubscribe failed: $it") })
            // A third reader asking no more than is held sends nothing.
            val third = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            assertEquals(emptyList(), r.packets())
            third().fold({ }, { error("refused: $it") })
            two.unsubscribe()
        }

    @Test
    fun aSecondReaderWaitsForTheFirstSubAckAndIsRefusedWithIt() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val first = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            val sub = r.subscribes().single()
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            assertEquals(emptyList(), r.packets(), "the second reader sends nothing while the first SUBSCRIBE is out")
            r.feed(proto.subAckRaw(r.listId(sub), 0x80))
            first().fold({ error("granted") }, { assertIs<SubscribeRefused>(it) })
            second().fold({ error("granted") }, { assertIs<SubscribeRefused>(it) })
        }
}

class Mqtt311FilterCountTest : FilterCountTests<Unit>(V311)

class Mqtt5FilterCountTest : FilterCountTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
