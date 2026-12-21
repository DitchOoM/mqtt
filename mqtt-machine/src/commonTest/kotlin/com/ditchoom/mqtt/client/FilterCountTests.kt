package com.ditchoom.mqtt.client

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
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
            backgroundScope.launch { b.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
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

    @Test
    fun aRaisedQosTheBrokerRefusesPutsTheFilterBackAsItWas() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val low = r.subscribed(MqttSubscribe(filter, QoS.AtMostOnce))
            val high = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QoS.ExactlyOnce)) }
            r.step()
            r.feed(proto.subAckRaw(r.listId(r.subscribes().single()), 0x80))
            high().fold({ error("granted") }, { assertIs<SubscribeRefused>(it) })
            val seen = ArrayList<String>()
            backgroundScope.launch { low.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            r.step()
            r.publishIn(ClientRig.q1(3), "a/b", "kept")
            assertEquals(listOf("kept"), seen, "the reader that held the filter before still has it")
            r.packets()
            // Held at QoS 0 again: a reader asking QoS 2 raises it again.
            backgroundScope.launch { r.mqtt.subscribe(MqttSubscribe(filter, QoS.ExactlyOnce)) }
            r.step()
            assertEquals("82", r.packets().single().substring(0, 2))
        }

    @Test
    fun aReaderArrivingWhileTheLastOneLeavesWaitsForTheUnsubscribe() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val a = r.subscribed(MqttSubscribe(filter, QOS1))
            val left = backgroundScope.launchAnswer { a.unsubscribe() }
            r.step()
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2))
            val arriving = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            assertEquals(emptyList(), r.packets(), "the new SUBSCRIBE may not pass the UNSUBSCRIBE still out")
            r.feed(proto.unsubAck(r.listId(unsub)))
            left().fold({ }, { error("unsubscribe failed: $it") })
            val sub = r.subscribes().single()
            r.feed(proto.subAck(r.listId(sub), QOS1))
            arriving().fold({ }, { error("refused: $it") })
        }

    @Test
    fun aReaderWaitingOnTheFirstSubscribeKeepsTheFilterWhenTheFirstReaderLeaves() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val first = backgroundScope.launch { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            val sub = r.subscribes().single()
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            first.cancel()
            r.step()
            r.feed(proto.subAck(r.listId(sub), QOS1))
            val kept = second().fold({ it }, { error("refused: $it") })
            assertEquals(emptyList(), r.packets(), "a reader still holds the filter: nothing is taken back")
            val seen = ArrayList<String>()
            backgroundScope.launch { kept.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            r.step()
            r.publishIn(ClientRig.q1(4), "a/b", "second")
            assertEquals(listOf("second"), seen)
        }

    @Test
    fun aGrantNobodyWaitsForAnyMoreIsTakenBack() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val first = backgroundScope.launch { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            val sub = r.subscribes().single()
            val second = backgroundScope.launch { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            first.cancel()
            second.cancel()
            r.step()
            r.feed(proto.subAck(r.listId(sub), QOS1))
            val unsub = r.packets().single()
            assertEquals("a2", unsub.substring(0, 2), "no reader is left: the grant is taken back")
            r.feed(proto.unsubAck(r.listId(unsub)))
            r.publishIn(ClientRig.q1(6), "a/b", "after")
            assertEquals(listOf(r.ack(PacketType.PubAck, 6)), r.packets())
            assertEquals(1L, r.mqtt.unmatched)
        }

    @Test
    fun aFreshSessionSubscribesOnceForTwoReadersOfAFilter() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            r.subscribed(MqttSubscribe(filter, QOS1))
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(MqttSubscribe(filter, QOS1)) }
            r.step()
            second()
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(com.ditchoom.mqtt.SessionPresent.Absent)
            val again = r.packets()
            assertEquals(1, again.size, "one broker filter, one SUBSCRIBE: $again")
            assertEquals("82", again.single().substring(0, 2))
        }
}

class Mqtt311FilterCountTest : FilterCountTests<Unit>(V311)

class Mqtt5FilterCountTest : FilterCountTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)

/** 3.1.1 has no subscription options: readers of a filter always hold it alike. */
class Mqtt311OptionsTest {
    @Test
    fun readersAskingOtherOptionsShareTheFilterBecauseTheVersionHasNone() =
        runTest {
            val r = ClientRig(V311, this)
            r.live()
            val filter = TopicFilter.of("a/b")
            r.subscribed(MqttSubscribe(filter, QOS1))
            val second =
                backgroundScope.launchAnswer {
                    r.mqtt.subscribe(MqttSubscribe(filter, QOS1).withLocalDelivery(com.ditchoom.mqtt.v5.LocalDelivery.NoLocal))
                }
            r.step()
            assertEquals(emptyList(), r.packets())
            second().fold({ }, { error("refused: $it") })
        }
}

/** 5.0 options belong to the broker's one subscription per filter. */
class Mqtt5OptionsTest {
    private val filter = TopicFilter.of("a/b")

    @Test
    fun aSecondReaderAskingOtherOptionsIsRefusedWithATypedFailureAndNothingIsSent() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val first = r.subscribed(MqttSubscribe(filter, QOS1))
            val second =
                backgroundScope.launchAnswer {
                    r.mqtt.subscribe(MqttSubscribe(filter, QOS1).withLocalDelivery(com.ditchoom.mqtt.v5.LocalDelivery.NoLocal))
                }
            r.step()
            assertEquals(emptyList(), r.packets())
            val refused = second().fold({ error("granted") }, { it })
            assertIs<FilterHeldWithOtherOptions>(refused)
            assertEquals("a/b", refused.filter.toString())
            // The first reader holds the filter as it was.
            val seen = ArrayList<String>()
            backgroundScope.launch { first.readEach { seen += it.payload.readText(it.payload.remaining(), Charset.UTF8) } }
            r.step()
            r.publishIn(q1(2), "a/b", "still")
            assertEquals(listOf("still"), seen)
        }

    @Test
    fun readersAskingTheSameOptionsShareTheFilter() =
        runTest {
            val r = ClientRig(V5, this)
            r.live()
            val same = MqttSubscribe(filter, QOS1).withRetainHandling(com.ditchoom.mqtt.v5.RetainHandling.DoNotSend)
            r.subscribed(same)
            val second = backgroundScope.launchAnswer { r.mqtt.subscribe(same) }
            r.step()
            assertEquals(emptyList(), r.packets())
            second().fold({ }, { error("refused: $it") })
        }
}
