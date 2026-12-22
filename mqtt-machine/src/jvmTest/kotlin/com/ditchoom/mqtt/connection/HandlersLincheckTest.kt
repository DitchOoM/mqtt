package com.ditchoom.mqtt.connection

import com.ditchoom.sansio.Nanos
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Two handlers of one message, a handler of another, and the close. Once the lane saw that nobody is at work, nobody begins; the handlers
 * of one message all get it or none does; and when the lane had to wait, the last one says so, once.
 */
internal class HandlersModel {
    private class Message(
        handlers: Int,
    ) {
        val handOut = HandOut().also { it.counted() }
        val pending = AtomicInteger(handlers)

        @Volatile var began = 0

        @Volatile var withheld = 0
    }

    private val told = AtomicInteger(0)
    private val handlers = Handlers { told.incrementAndGet() }
    private val shared = Message(2)
    private val other = Message(1)

    @Volatile private var laneWaits = false

    @Volatile private var laneIsDone = false

    private fun handle(m: Message) {
        if (m.handOut.begins(handlers)) {
            m.began++
            check(m.withheld == 0) { "one handler got it, and another did not" }
            check(!laneIsDone) { "a handler began after the lane saw that nobody is at work" }
        } else {
            m.withheld++
            check(m.began == 0) { "one handler got it, and another did not" }
        }
        if (m.pending.decrementAndGet() == 0 && m.handOut.end() == HandOut.Ended.Handled) handlers.end()
    }

    @Operation(runOnce = true)
    fun first() = handle(shared)

    @Operation(runOnce = true)
    fun second() = handle(shared)

    @Operation(runOnce = true)
    fun another() = handle(other)

    @Operation(runOnce = true)
    fun close() {
        handlers.close(Nanos(0), 5.seconds)
        if (handlers.isQuiet) laneIsDone = true else laneWaits = true
    }

    /** Between any two steps of the model's life with no thread running: whoever waited was woken, once. */
    @Validate
    fun theLaneWasWoken() {
        check(told.get() <= 1) { "told ${told.get()} times" }
        if (laneWaits && handlers.isQuiet) check(told.get() == 1) { "the lane waits for nobody" }
    }

    @Operation(runOnce = true)
    fun look() = run { if (handlers.isClosed && handlers.isQuiet) laneIsDone = true }
}

class HandlersLincheckTest {
    @Test
    fun whatBeganIsWaitedForAndNothingBeginsAfter() =
        ModelCheckingOptions()
            .iterations(60)
            .invocationsPerIteration(2_000)
            .threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(1)
            .check(HandlersModel::class.java)
}
