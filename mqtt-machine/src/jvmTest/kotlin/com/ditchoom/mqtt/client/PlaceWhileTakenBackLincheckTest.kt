@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.Dispatchers
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

/**
 * A question is taken back while another thread places it: whatever wins, a message that was taken back holds no caller's place. The real
 * client, which has not run yet: its lane has the first pass, with no link, when the threads are done.
 */
internal class TakeBackWhilePlacingModel :
    PlacementClaim,
    PublishTracker {
    // The session makes its table at the first place, inside the scenario: Lincheck takes a loop over more than 50 slots for a livelock.
    private val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 2))
    private val core = Core311(VirtualTransport(VirtualClock()), Mqtt311Connect("rig"), settings)

    private class Use(
        val from: Retractable,
        val generation: Long,
    )

    @Volatile private var use: List<Use> = emptyList()

    @Volatile private var takenBack = false

    private val draft = core.draft(ClientRig.payload("hello")) as ClientCore.Draft

    override fun placed(
        from: Retractable,
        generation: Long,
    ): Boolean {
        use = listOf(Use(from, generation))
        return true
    }

    override fun moved(to: PublishState) = Unit

    @Operation(nonParallelGroup = "placer", runOnce = true)
    fun place() {
        core.placeQuestionNow(draft, TopicName.of("t"), QoS.AtLeastOnce, Unit, this, this)
    }

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun takeBack() {
        for (u in use) if (u.from.takeBack(u.generation) == Retraction.TakenBack) takenBack = true
    }

    @Validate
    fun aMessageTakenBackHoldsNoPlace() {
        suspend { core.run() }.startCoroutine(Continuation(Dispatchers.Unconfined) { })
        val left = core.unsettled()
        check(!takenBack || left == 0) { "taken back, and $left place is still held" }
    }
}

class PlaceWhileTakenBackLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(3)
            .invocationsPerIteration(2_000)

    @Test
    fun aMessageTakenBackWhileItIsPlacedHoldsNoPlace() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(TakeBackWhilePlacingModel::place) }
                    thread { actor(TakeBackWhilePlacingModel::takeBack) }
                }
            }.check(TakeBackWhilePlacingModel::class.java)
}
