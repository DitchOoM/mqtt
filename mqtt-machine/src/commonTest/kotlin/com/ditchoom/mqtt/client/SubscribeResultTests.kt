package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The block form of subscribe answers one of Acked | Refused | GrantedTooLow | NotSubscribed. The block runs only for Acked; a grant
 * below what the caller needs is decided before it, and the filter is unsubscribed again then. Both versions' refusal codes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class SubscribeResultTests<C : Any> internal constructor(
    private val proto: Proto<C>,
    private val refusal: Int,
) {
    private val filter = TopicFilter.of("sub/result")

    private fun ClientRig<C>.isUnsubscribe(packet: String) = packet.startsWith("a2")

    @Test
    fun aGrantedSubscribeRunsTheBlockWithTheGrantAndLeavingItUnsubscribes() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            var seen: QoS? = null
            val answer =
                backgroundScope.launchAnswer {
                    r.mqtt.subscribe(filter, QoS.AtLeastOnce) {
                        seen = granted
                        42
                    }
                }
            r.step()
            r.feed(proto.subAck(r.listId(r.packets().single()), QoS.AtLeastOnce))
            val acked = assertIs<SubscribeResult.Acked<Int>>(answer())
            assertEquals(QoS.AtLeastOnce, acked.granted)
            assertEquals(42, acked.value)
            assertEquals(QoS.AtLeastOnce, seen, "granted is readable inside the block")
            assertTrue(r.packets().single().let { r.isUnsubscribe(it) }, "leaving the block sends UNSUBSCRIBE")
        }

    @Test
    fun aRefusedSubscribeNeverRunsTheBlock() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            var ran = false
            val answer = backgroundScope.launchAnswer { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { ran = true } }
            r.step()
            r.feed(proto.subAckRaw(r.listId(r.packets().single()), refusal))
            val refused = assertIs<SubscribeResult.Refused>(answer())
            assertEquals(refusal.toLong(), refused.code.wire)
            assertFalse(ran)
            assertEquals(emptyList(), r.packets(), "nothing was granted, so there is nothing to unsubscribe")
        }

    @Test
    fun aGrantBelowWhatTheCallerNeedsIsDecidedBeforeTheBlockAndUnsubscribes() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            var ran = false
            val answer =
                backgroundScope.launchAnswer {
                    r.mqtt.subscribe(filter, QoS.ExactlyOnce, atLeast = QoS.AtLeastOnce) { ran = true }
                }
            r.step()
            r.feed(proto.subAck(r.listId(r.packets().single()), QoS.AtMostOnce))
            val low = assertIs<SubscribeResult.GrantedTooLow>(answer())
            assertEquals(QoS.AtMostOnce, low.granted)
            assertEquals(QoS.AtLeastOnce, low.needed)
            assertFalse(ran, "decided before the block")
            assertTrue(r.packets().single().let { r.isUnsubscribe(it) }, "the client unsubscribes then")
        }

    @Test
    fun aSubscribeTheSessionEndsBeforeTheBrokerAnswersIsNotSubscribed() =
        runTest {
            val settings =
                MqttSettings.Default.withReconnect(
                    com.ditchoom.sansio.Reconnect
                        .with { _, _, _ -> com.ditchoom.sansio.ReconnectDecision.GiveUp },
                )
            val r = ClientRig(proto, this, settings)
            r.start()
            var ran = false
            val answer = backgroundScope.launchAnswer { r.mqtt.subscribe(filter, QoS.AtLeastOnce) { ran = true } }
            r.step()
            r.dial().lose()
            r.step()
            assertIs<SubscribeResult.NotSubscribed>(answer())
            assertFalse(ran)
        }
}

class Mqtt311SubscribeResultTest : SubscribeResultTests<Unit>(V311, 0x80)

class Mqtt5SubscribeResultTest : SubscribeResultTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5, 0x8F)
