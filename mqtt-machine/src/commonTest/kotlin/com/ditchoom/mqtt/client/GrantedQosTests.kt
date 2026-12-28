package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The server may take a subscription at a lower QoS than asked (SUBACK, 3.1.1 §3.9.3 and 5.0 §3.9.3); that is never silent: the
 * subscription says [MqttSubscription.granted], and every reader of one filter says the same.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class GrantedQosTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = TopicFilter.of("granted/#")

    /** Subscribes at [asked] and answers the SUBACK with [granted]. */
    private fun ClientRig<C>.grantedBy(
        scope: CoroutineScope,
        asked: QoS,
        granted: QoS,
    ): MqttSubscription {
        val answer = scope.launchAnswer { mqtt.core.subscribe(MqttSubscribe(filter, asked)) }
        step()
        feed(proto.subAck(listId(packets().single()), granted))
        return answer().fold({ it }, { fail("refused: $it") })
    }

    /** A second reader of the same filter, which the server already holds. */
    private fun ClientRig<C>.joined(
        scope: CoroutineScope,
        asked: QoS,
    ): MqttSubscription {
        val answer = scope.launchAnswer { mqtt.core.subscribe(MqttSubscribe(filter, asked)) }
        step()
        return answer().fold({ it }, { fail("refused: $it") })
    }

    @Test
    fun theGrantedQosIsWhatTheServerAnsweredForEachOfTheThreeValues() =
        runTest {
            for (granted in QoS.entries) {
                val r = ClientRig(proto, this)
                r.live()
                val sub = r.grantedBy(backgroundScope, QoS.ExactlyOnce, granted)
                assertEquals(granted, sub.granted, "SUBACK granted $granted")
            }
        }

    @Test
    fun aServerThatGrantsLessThanAskedIsNotSilent() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val sub = r.grantedBy(backgroundScope, QoS.ExactlyOnce, QoS.AtLeastOnce)
            assertEquals(QoS.AtLeastOnce, sub.granted)
        }

    @Test
    fun everyReaderOfOneFilterSeesTheSameGrantedQos() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val first = r.grantedBy(backgroundScope, QoS.ExactlyOnce, QoS.AtLeastOnce)
            // A second reader joins a filter the server holds at 1: it asked for 2 or 0, and sees what the server holds.
            val second = r.joined(backgroundScope, QoS.AtMostOnce)
            assertEquals(QoS.AtLeastOnce, second.granted)
            assertEquals(first.granted, second.granted)
        }

    @Test
    fun aFreshSessionThatGrantsDifferentlyChangesWhatEveryReaderSees() =
        runTest {
            val r = ClientRig(proto, this)
            r.live()
            val first = r.grantedBy(backgroundScope, QoS.ExactlyOnce, QoS.ExactlyOnce)
            val second = r.joined(backgroundScope, QoS.AtMostOnce)
            r.link.lose()
            r.step()
            r.clock.advance(60_000_000_000)
            r.step()
            r.reconnect(SessionPresent.Absent)
            val again = r.packets().single()
            r.feed(proto.subAck(r.listId(again), QoS.AtMostOnce))
            assertEquals(QoS.AtMostOnce, first.granted)
            assertEquals(QoS.AtMostOnce, second.granted)
        }
}

class Mqtt311GrantedQosTest : GrantedQosTests<Unit>(V311)

class Mqtt5GrantedQosTest : GrantedQosTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
