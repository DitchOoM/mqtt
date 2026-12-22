@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

/** A client with one QoS 1 publish waiting in its queue, and the real pooled operation behind it. */
internal class QueuedPublish {
    val core = Core311(VirtualTransport(VirtualClock()), Mqtt311Connect("rig"), MqttSettings.Default)

    fun publish() {
        val block: suspend () -> Unit = {
            core.publish(TopicName.of("t/a"), ClientRig.payload("hello"), QoS.AtLeastOnce, Retain.NotRetained, PublishState.Queued)
        }
        block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
    }

    init {
        publish()
    }

    val listed: OutgoingPublish = core.outgoing().single()
    val op: ClientPublish = core.everMade().single()
}

/** A snapshot of the outgoing list while the session writes a message for the first time: the message is unfinished throughout. */
internal class OutgoingDuringFirstWriteModel {
    private val queued = QueuedPublish()

    @Operation(nonParallelGroup = "reader")
    fun listed(): Int = queued.core.outgoing().size

    @Operation(nonParallelGroup = "lane")
    fun firstWrite(): Boolean = queued.op.claimForWrite()
}

/** The caller takes a message back while the lane lets its operation go and the next publish uses it: the totals stay those of the queue. */
internal class OutgoingCountModel {
    private val queued = QueuedPublish()
    private var published = 0

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun takeBack(): Retraction = queued.listed.takeBack()

    @Operation(nonParallelGroup = "lane", runOnce = true)
    fun letGoAndPublishAgain() {
        if (!queued.op.isTakenBack()) return
        queued.core.recycle(queued.op)
        queued.publish()
        published++
    }

    @Validate
    fun theTotalsAreThoseOfTheList() {
        val list = queued.core.outgoing()
        check(queued.core.outgoingCount() == list.size) { "counted ${queued.core.outgoingCount()}, listed ${list.size}" }
        check((queued.core.outgoingBytes() == 0L) == list.isEmpty()) { "${queued.core.outgoingBytes()} B for ${list.size}" }
        check(published == 0 || list.size == 1)
    }
}

class OutgoingLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(4)
            .invocationsPerIteration(1_000)

    @Test
    fun aMessageInItsFirstWriteIsStillListed() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(OutgoingDuringFirstWriteModel::listed) }
                    thread { actor(OutgoingDuringFirstWriteModel::firstWrite) }
                }
            }.check(OutgoingDuringFirstWriteModel::class.java)

    @Test
    fun aTakenBackMessageIsUncountedOnceEvenWhenItsOperationIsUsedAgainAtOnce() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(OutgoingCountModel::takeBack) }
                    thread { actor(OutgoingCountModel::letGoAndPublishAgain) }
                }
            }.check(OutgoingCountModel::class.java)
}
