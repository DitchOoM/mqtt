package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.q1
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.Reconnect
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Every way a client can end gives back all the memory it asked its transport for. On the JVM the garbage collector hides a holder; in
 * wasm's linear memory (and in any native pool) it stays taken for the life of the process, which is how one of these once ran a test
 * run out of memory. The client's memory is an [AuditedMemory], and after each ending nothing of it is still out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class EndingsReleaseMemoryTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val filter = TopicFilter.of("audit/ending/with/a/length/of/its/own/#")
    private val topic = TopicName.of("audit/ending/with/a/length/of/its/own/x")

    private fun rig(
        scope: TestScope,
        audit: AuditedMemory,
    ) = ClientRig(proto, scope, memory = audit)

    private fun AuditedMemory.assertNothingOut(ending: String) =
        assertEquals(0, live, "$ending left buffers of these sizes out: ${describe()}")

    private fun ClientRig<C>.closeAndEnd() {
        mqtt.close()
        step()
        link.finish()
        step()
    }

    @Test
    fun aClientThatSubscribedAndPublishedAndClosed() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            val sub = r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            r.publishIn(q1(1), "audit/ending/with/a/length/of/its/own/x", "hello")
            sub.hashCode()
            r.closeAndEnd()
            audit.assertNothingOut("a client closed after subscribing and receiving")
        }

    @Test
    fun aPublishCancelledBeforeItsAnswer() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            val job = backgroundScope.launch { r.mqtt.publish(topic, "payload".toReadBuffer(), Confirmed.AtLeastOnce) }
            r.step()
            job.cancel()
            r.step()
            r.closeAndEnd()
            audit.assertNothingOut("a publish cancelled before its answer")
        }

    @Test
    fun aPublishNeverAnswered() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            backgroundScope.launch { r.mqtt.publish(topic, "payload".toReadBuffer(), Confirmed.ExactlyOnce) }
            r.step()
            r.closeAndEnd()
            audit.assertNothingOut("a publish nobody answered")
        }

    @Test
    fun aSubscriptionLeftEarly() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            val sub = r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            (sub as Route).leave()
            r.step()
            r.closeAndEnd()
            audit.assertNothingOut("a subscription left before its end")
        }

    @Test
    fun aMessageNobodyReads() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            repeat(3) { r.publishIn(q1(it + 1), "audit/ending/with/a/length/of/its/own/x", "unread") }
            r.closeAndEnd()
            audit.assertNothingOut("messages nobody read")
        }

    @Test
    fun aLinkCutAndTheClientClosedWhileItIsDown() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = rig(this, audit)
            r.live()
            r.subscribed(MqttSubscribe(filter, QoS.AtLeastOnce))
            r.link.lose()
            r.step()
            r.mqtt.close()
            r.step()
            audit.assertNothingOut("a link cut and the client closed")
        }

    @Test
    fun aQueuedPublishDroppedWhenTheClientGivesUp() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(proto, this, MqttSettings.Default.withReconnect(Reconnect.Never), memory = audit)
            r.start()
            var answered: PublishResult? = null
            backgroundScope.launch { answered = r.mqtt.publish(topic, "queued".toReadBuffer(), Confirmed.AtLeastOnce) }
            r.step()
            // The client gives up on its first dial: the queued message is dropped with it.
            r.dial().lose()
            r.step()
            assertEquals(PublishResult.NotSent::class, answered!!::class, "it was never sent: $answered")
            audit.assertNothingOut("a queued publish dropped when the client gave up")
        }
}

class Mqtt311EndingsReleaseMemoryTest : EndingsReleaseMemoryTests<Unit>(V311)

class Mqtt5EndingsReleaseMemoryTest : EndingsReleaseMemoryTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)

/**
 * The two 3.1.1 endings that make a second connection: the wipe of a session an earlier process left, and the clean connection that
 * makes the broker forget the session at close. Scripted as the session tests do; nothing of the client's memory stays out.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt311SecondConnectionReleaseMemoryTest {
    private fun answered(
        r: ClientRig<Unit>,
        link: com.ditchoom.sansio.testkit.MachineHarness,
        present: com.ditchoom.mqtt.SessionPresent,
    ) {
        link.writtenHex()
        link.feed(V311.connAck(present, 0xFFFF))
        r.step()
    }

    @Test
    fun theWipeOfAnEarlierProcessesSession() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(V311, this, memory = audit, automatic = true)
            r.start()
            val first = r.transport.open()
            answered(r, first, com.ditchoom.mqtt.SessionPresent.Present)
            first.finish()
            r.step()
            val wipe = r.transport.open()
            answered(r, wipe, com.ditchoom.mqtt.SessionPresent.Absent)
            wipe.finish()
            r.step()
            val kept = r.transport.open()
            answered(r, kept, com.ditchoom.mqtt.SessionPresent.Absent)
            r.link = kept
            r.closeAndEndLink()
            audit.assertNothingOut("the wipe and the client closed after it")
        }

    @Test
    fun theCleanConnectionThatMakesTheBrokerForgetAtClose() =
        runTest {
            val audit = AuditedMemory(BufferFactory.Default)
            val r = ClientRig(V311, this, memory = audit, automatic = true)
            r.live()
            r.mqtt.close()
            r.step()
            r.link.finish()
            r.step()
            val forget = r.transport.open()
            answered(r, forget, com.ditchoom.mqtt.SessionPresent.Absent)
            forget.finish()
            r.step()
            assertNotNull(r.closed, "the client ended")
            audit.assertNothingOut("the clean connection at close")
        }

    private fun AuditedMemory.assertNothingOut(ending: String) =
        assertEquals(0, live, "$ending left buffers of these sizes out: ${describe()}")

    private fun ClientRig<Unit>.closeAndEndLink() {
        mqtt.close()
        step()
        link.finish()
        step()
        val forget = transport.open()
        forget.writtenHex()
        forget.feed(V311.connAck(com.ditchoom.mqtt.SessionPresent.Absent, 0xFFFF))
        step()
        forget.finish()
        step()
    }
}
