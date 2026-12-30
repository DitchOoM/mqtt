package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A question is taken back in the very moment its PUBLISH is placed, at each point where another thread could be: forced, on one thread.
 * The recording's clock is read at those points, and there the caller takes it back; the lane's pass runs right there too, so also the
 * order in which the lane has looked at the message already and the take-back finds it not submitted yet.
 */
@OptIn(RecordsRealBytes::class)
class TakeBackWhilePlacedTests {
    private class Interleaving(
        private val clock: Clock,
    ) : Clock by clock {
        var reads = 0
        var at = -1
        var then: () -> Unit = {}

        override fun now(): Nanos {
            if (reads++ == at) then()
            return clock.now()
        }
    }

    /** Runs what it is given right where it is given, also inside what it runs already (`Unconfined` would queue that). */
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    private object NobodyFollows : PublishTracker {
        override fun moved(to: PublishState) = Unit
    }

    private class Placed(
        val reads: Int,
        val takenBack: Boolean,
    )

    private fun takeBackAt(point: Int): Placed {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val between = Interleaving(clock)
        transport.replaying = Replaying.of(Recorder(1_000_000.bytes, WhenFull.Stop), between, BufferFactory.managed())
        val core = Core311(transport, Mqtt311Connect("rig"), MqttSettings.Default)
        val scope = CoroutineScope(Here + Job())
        scope.launch { core.run() }
        val draft = core.draft(ClientRig.payload("hello")) as ClientCore.Draft
        var takeBack: () -> Retraction = { Retraction.TooLate }
        var takenBack = false
        between.reads = 0
        between.at = point
        between.then = { takenBack = takeBack() == Retraction.TakenBack }
        core.placeQuestionNow(draft, TopicName.of("t"), QoS.AtLeastOnce, Unit, NobodyFollows) { from, generation ->
            takeBack = { from.takeBack(generation) }
            true
        }
        val reads = between.reads
        between.at = -1
        val waiting = if (takenBack) 0 else 1
        assertEquals(waiting, core.unsettled(), "point $point, taken back: $takenBack: places held while no link is up")
        val link = transport.open()
        link.discardOutput()
        link.feed(V311.connAck(SessionPresent.Absent, 0xFFFF))
        val sent = link.writtenHex().windowed(HELLO.length).count { it == HELLO }
        assertEquals(waiting, sent, "point $point, taken back: $takenBack: times the message was sent")
        scope.cancel()
        return Placed(reads, takenBack)
    }

    @Test
    fun aQuestionTakenBackWhileItsPublishIsPlacedHoldsNoPlaceAndIsNeverSent() {
        val points = takeBackAt(-1).reads
        val takenBack = (0 until points).count { takeBackAt(it).takenBack }
        assertEquals(true, takenBack >= 2, "taken back at $takenBack of $points points: too few to be on both sides of the submit")
    }

    private companion object {
        /** "hello" as [writtenHex] shows it. */
        const val HELLO = "68656c6c6f"
    }
}
