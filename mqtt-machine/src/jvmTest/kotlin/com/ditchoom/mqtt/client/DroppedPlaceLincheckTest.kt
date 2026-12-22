@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.From
import com.ditchoom.mqtt.connection.Inbound
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.Reception
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * The session's own ring, record and orphans, model checked: one QoS 2 message is being handled; its handler settles from any
 * thread while the lane ends links, takes redeliveries and retires. Every result is that of some order of the same steps, so a
 * settle is never lost: whatever the interleaving, the next redelivery is answered by it (3.1.1 and 5.0 section 4.3.3).
 */
internal open class DroppedPlaceModel {
    protected val machines =
        MqttMachines(V311.wire(0, SessionStart.Resume, 4), Limits.Default, Nowhere, 15.seconds, 5.seconds, memory = BufferFactory.managed())
    private val first: Seq
    private var settled = false

    init {
        val session = Session(machines, Limits.Default, Reconnect.Never)
        machines.machine(session, LinkAttempt.First)
        first = machines.places.reserve(MESSAGE, Nanos(0), { error("full") }) { it }
        machines.places.dropped(ID, QoS.ExactlyOnce.level, Unretired.Open)
    }

    protected open fun drop() = machines.places.dropPlaces { id, qos, was -> machines.places.dropped(id, qos, was) }

    /** The handler finishes, once. */
    @Operation(nonParallelGroup = "handler")
    fun settle(): String {
        if (settled) return "over"
        settled = true
        return machines.places.settle(first, Settlement.Done).toString()
    }

    @Operation(nonParallelGroup = "lane")
    fun linkEnds() = drop()

    @Operation(nonParallelGroup = "lane")
    fun redeliver(): Boolean {
        val orphan = machines.places.orphan(ID) ?: return false
        return machines.places.adopt(orphan, MESSAGE, Nanos(0))
    }

    /** How many acknowledgements leave now. */
    @Operation(nonParallelGroup = "lane")
    fun acknowledge(): Int = machines.places.ring.retire { _, how -> machines.places.retired(ID, how) }

    private object Nowhere : Inbound {
        override fun atMostOnce(
            kept: ByteSegments,
            topic: InboundTopic,
            carries: CarriedIds,
        ) = Unit

        override fun ordered(
            seq: Seq,
            kept: ByteSegments,
            topic: InboundTopic,
            carries: CarriedIds,
            from: From,
        ) = Reception.Taken

        override fun connected(resumed: Boolean) = Unit

        override fun linkEnded() = Unit
    }

    private companion object {
        const val ID = 5
        val MESSAGE = ID or (QoS.ExactlyOnce.level shl 16)
    }
}

/** Control: the places are dropped first and get their orphans next. MUST fail. */
internal class OwnedAfterTheDropModel : DroppedPlaceModel() {
    override fun drop() {
        val open = ArrayList<Pair<Int, Int>>()
        val dropped =
            machines.places.ring.reset { payload, was ->
                if (was == Unretired.Open) open += (payload and 0xFFFF).toInt() to ((payload ushr 16) and 3).toInt()
            }
        machines.places.ownPlaces()
        machines.places.headSeq += dropped
        for ((id, qos) in open) machines.places.dropped(id, qos, Unretired.Open)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(50)
        .invocationsPerIteration(2_000)
        .threads(2)
        .actorsPerThread(3)
        .actorsBefore(1)
        .actorsAfter(3)
        .addCustomScenario {
            parallel {
                thread { actor(DroppedPlaceModel::settle) }
                thread { actor(DroppedPlaceModel::linkEnds) }
            }
            post {
                actor(DroppedPlaceModel::redeliver)
                actor(DroppedPlaceModel::acknowledge)
            }
        }

class DroppedPlaceLincheckTest {
    @Test
    fun aSettleDuringTheDropOfItsPlaceIsNeverLost() = options().check(DroppedPlaceModel::class.java)
}

class OwnedAfterTheDropLincheckTest {
    @Test
    fun theControlThatOwnsAPlaceAfterItsDropIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(OwnedAfterTheDropModel::class.java) }
    }
}
