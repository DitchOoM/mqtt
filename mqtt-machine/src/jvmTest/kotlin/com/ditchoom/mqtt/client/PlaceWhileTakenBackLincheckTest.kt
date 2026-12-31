@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.assertCaught
import com.ditchoom.mqtt.connection.V311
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
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains

/**
 * A question is taken back while another thread places it: whatever wins, a message that was taken back holds no caller's place and never
 * reaches the broker, and one that was not reaches it once. The real client, which has not run yet: its lane has the first pass, with no
 * link, when the threads are done, and a link after that.
 *
 * The session has room for four operations, not the default 1024: it makes its slots at the first reservation, so in [place], and Lincheck
 * takes a loop of more than 50 turns there for one that never ends ("The execution has hung").
 */
internal open class TakeBackWhilePlacingModel :
    PlacementClaim,
    PublishTracker {
    private val transport = VirtualTransport(VirtualClock())
    protected val core =
        Core311(transport, Mqtt311Connect("rig"), MqttSettings.Default.withLimits(Limits.Default.withMaxInFlightOps(OPERATIONS)))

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

    protected open fun retract(
        from: Retractable,
        generation: Long,
    ): Cancellation = from.cancel(generation)

    @Operation(nonParallelGroup = "placer", runOnce = true)
    fun place() {
        core.placeQuestionNow(draft, TopicName.of("t"), QoS.AtLeastOnce, Unit, this, this)
    }

    @Operation(nonParallelGroup = "caller", runOnce = true)
    fun cancel() {
        for (u in use) if (retract(u.from, u.generation) == Cancellation.Cancelled) takenBack = true
    }

    @Validate
    fun aMessageTakenBackIsGoneAndAnyOtherIsSentOnce() {
        suspend { core.run() }.startCoroutine(Continuation(Dispatchers.Unconfined) { })
        val left = core.unsettled()
        // Lincheck may also run one of the two operations alone: with nothing placed there is nothing to send.
        val waiting = if (use.isEmpty() || takenBack) 0 else 1
        check(left == waiting) { "taken back: $takenBack, and $left places are held, not $waiting" }
        val link = transport.open()
        link.discardOutput()
        link.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
        val sent = link.writtenHex().windowed(MESSAGE.length).count { it == MESSAGE }
        check(sent == waiting) { "taken back: $takenBack, and the message was sent $sent times, not $waiting" }
    }

    private companion object {
        const val OPERATIONS = ClientCore.CONTROL_PLACES + 2

        /** The payload, "hello", as [writtenHex] shows it. */
        const val MESSAGE = "68656c6c6f"
    }
}

/**
 * Control: a take-back asks the session to give the message up without looking whether it was submitted, as before 598b8e34. The session
 * frees the slot and tells nobody, so the caller's place is held for ever. MUST fail.
 */
internal class AsksBeforeItIsSubmittedModel : TakeBackWhilePlacingModel() {
    override fun retract(
        from: Retractable,
        generation: Long,
    ): Cancellation {
        val op = from as ClientPublish
        val bytes = op.heldBytes
        if (!op.claimForTakeBack(generation)) return Cancellation.TooLate
        core.uncounted(op, generation, bytes)
        core.giveBytes(bytes)
        val _ = core.session.cancelQueued(op.seq)
        return Cancellation.Cancelled
    }
}

private fun check(model: KClass<out TakeBackWhilePlacingModel>) =
    ModelCheckingOptions()
        .threads(2)
        .actorsPerThread(1)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(3)
        .invocationsPerIteration(2_000)
        .addCustomScenario {
            parallel {
                thread { actor(TakeBackWhilePlacingModel::place) }
                thread { actor(TakeBackWhilePlacingModel::cancel) }
            }
        }.check(model.java)

class PlaceWhileTakenBackLincheckTest {
    @Test
    fun aMessageTakenBackWhileItIsPlacedHoldsNoPlaceAndIsNotSent() = check(TakeBackWhilePlacingModel::class)
}

class AsksBeforeItIsSubmittedLincheckTest {
    @Test
    fun theControlThatAsksTheSessionTooEarlyIsCaught() {
        val caught = assertCaught { check(AsksBeforeItIsSubmittedModel::class) }
        assertContains(caught.message.orEmpty(), "taken back: true, and 1 places are held, not 0")
    }
}
