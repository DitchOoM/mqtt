package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.QOS1
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.Limits
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * An UNSUBSCRIBE the client sends for a filter nobody reads any more (a raise the broker refused, left with no reader)
 * needs a place in the session. When none is free it waits for one: the broker never keeps a subscription nobody reads,
 * and a caller's place is never found missing (the count of places and the session's room agree).
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class TakeBackQueueTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** Two callers' places in a session of four: the UNSUBSCRIBEs below outnumber them. */
    private val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 2))

    private val filters = (1..4).map { TopicFilter.of("f/$it") }

    /** Plays the broker: answers every refusal at once and every UNSUBSCRIBE only when nothing else can move. */
    private inner class Broker(
        val r: ClientRig<C>,
    ) {
        val unsubscribed = ArrayList<String>()
        private val unanswered = ArrayDeque<String>()

        /** The packets the client wrote, sorted: UNSUBSCRIBEs are kept for later, a SUBSCRIBE is returned. */
        fun takeSubscribe(): String? {
            var sub: String? = null
            for (p in r.packets()) {
                when (p.substring(0, 2)) {
                    "a2" -> {
                        unanswered.addLast(p)
                        unsubscribed += p
                    }
                    "82" -> sub = p
                    else -> Unit
                }
            }
            return sub
        }

        /** Runs the client until [done]; when it is stuck, the oldest UNSUBSCRIBE is answered. */
        fun until(done: () -> Boolean) {
            while (true) {
                r.step()
                takeSubscribe()?.let { error("unexpected SUBSCRIBE $it") }
                if (done()) return
                val next = unanswered.removeFirstOrNull() ?: error("stuck: nothing to answer")
                r.feed(proto.unsubAck(r.listId(next)))
            }
        }

        /** Runs until the client has written a SUBSCRIBE, answering UNSUBSCRIBEs when it is stuck, and returns it. */
        fun untilSubscribe(): String {
            var found: String? = null
            while (true) {
                r.step()
                found = takeSubscribe() ?: found
                if (found != null) return found
                val next = unanswered.removeFirstOrNull() ?: error("stuck: no SUBSCRIBE and nothing to answer")
                r.feed(proto.unsubAck(r.listId(next)))
            }
        }

        fun answerAll() {
            while (true) {
                r.step()
                takeSubscribe()
                val next = unanswered.removeFirstOrNull() ?: return
                r.feed(proto.unsubAck(r.listId(next)))
            }
        }
    }

    /** A call the test started: [done] once it answered. */
    private class Call<T> {
        var result: Result<T>? = null
        val done: Boolean get() = result != null

        fun get(): T = (result ?: throw AssertionError("still waiting")).getOrThrow()
    }

    private fun <T> TestScope.call(block: suspend () -> T): Call<T> {
        val c = Call<T>()
        backgroundScope.launch { c.result = runCatching { block() } }
        return c
    }

    @Test
    fun takeBacksThatOutnumberTheSessionsRoomAllReachTheBrokerAndNoCallerIsFoundWithoutRoom() =
        runTest {
            val r = ClientRig(proto, this, settings)
            r.live()
            val broker = Broker(r)
            val held = filters.map { r.subscribed(MqttSubscribe(it, QoS.AtMostOnce)) }
            for (i in filters.indices) {
                // A reader raising the QoS, the reader that held it leaving, then the broker refusing the raise: no reader is left.
                val raising = call { r.mqtt.core.subscribe(MqttSubscribe(filters[i], QoS.ExactlyOnce)) }
                val sub = broker.untilSubscribe()
                val leaving = call { held[i].unsubscribe() }
                broker.until { leaving.done }
                leaving.get().fold({ }, { error("unsubscribe failed: $it") })
                r.feed(proto.subAckRaw(r.listId(sub), 0x80))
                raising.get().fold({ error("granted") }, { assertIs<SubscribeRefused>(it) })
            }
            // Every refused filter's UNSUBSCRIBE is unanswered or waiting for a place: a caller still gets its place.
            val published =
                call { r.mqtt.core.publish(TopicName.of("t/a"), payload("one"), QoS.AtLeastOnce, Retain.NotRetained, Until.Placed) }
            broker.until { published.done }
            assertSame(PublishAnswer.Placed, published.get())
            broker.answerAll()
            for (f in filters) {
                val hex = f.toString().map { it.code.toString(16) }.joinToString("")
                assertEquals(1, broker.unsubscribed.count { it.contains(hex) }, "one UNSUBSCRIBE for $f: ${broker.unsubscribed}")
            }
            assertEquals(filters.size, broker.unsubscribed.size)
        }
}

class Mqtt311TakeBackQueueTest : TakeBackQueueTests<Unit>(V311)

class Mqtt5TakeBackQueueTest : TakeBackQueueTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)
