package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.Orphan
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.jetbrains.lincheck.LincheckAssertionError

/**
 * The orphan of a QoS 2 message, model checked: its handler settles from any thread (`settle`), the lane adopts a redelivery's
 * place (`adopt`) and drops places when a link ends (`linkEnds`). Run in parallel, every result of an operation is that of **some** order of the same operations run one after the other: a place that is
 * adopted is answered exactly once by whatever the handler said, a dropped place is never answered, and a settle that meets a dropped
 * place does not spin forever. The three steps were only tested in sequence before.
 *
 * The control below breaks one step and MUST fail: it shows that the check can see.
 */
@OptIn(ExperimentalSansIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
open class OrphanModel {
    private val orphan = Orphan(7, 100L)

    protected fun answeredBlindly(place: Int) {
        answered[place].incrementAndGet()
    }

    // One cell per place a redelivery reserves: what the ring holds of it, and how many answers it got.
    private val cells = Array(PLACES) { AtomicInteger(FREE) }
    private val answered = Array(PLACES) { AtomicInteger(0) }
    private var next = 0

    protected open fun ringSettle(
        place: Long,
        how: Settlement,
    ): Settle {
        val i = place.toInt()
        while (true) {
            val seen = cells[i].get()
            when (seen) {
                DROPPED -> return Settle.Superseded
                LIVE ->
                    if (cells[i].compareAndSet(LIVE, if (how == Settlement.Done) ANSWERED_DONE else ANSWERED_ABANDONED)) {
                        answered[i].incrementAndGet()
                        return Settle.Settled
                    }
                else -> return Settle.AlreadySettled
            }
        }
    }

    @Operation(nonParallelGroup = "handler")
    fun settleDone(): Int = orphan.settle(Settlement.Done, { true }) { ringSettle(it, Settlement.Done) }.raw

    @Operation(nonParallelGroup = "handler")
    fun settleAbandoned(): Int = orphan.settle(Settlement.Abandoned, { true }) { ringSettle(it, Settlement.Abandoned) }.raw

    @Operation(nonParallelGroup = "lane")
    fun adopt(): Int {
        if (next >= PLACES || Orphan.isLinked(orphan.state.load())) return -1
        val place = next++
        cells[place].set(LIVE)
        orphan.adopt(place.toLong()) { how -> ringSettle(place.toLong(), how) }
        return place
    }

    @Operation(nonParallelGroup = "lane")
    fun linkEnds() {
        // The ring drops its unanswered places first; the orphan is put back to open next (as the lane does, place by place).
        for (i in 0 until PLACES) cells[i].compareAndSet(LIVE, DROPPED)
        orphan.linkEnded()
    }

    /** After every run: no place was answered twice, a dropped place never, and a settled orphan leaves no live place unanswered. */
    @Validate
    fun everyPlaceEndedRight() {
        val settled = Orphan.kind(orphan.state.load()).let { it == Orphan.DONE || it == Orphan.ABANDONED }
        for (i in 0 until PLACES) {
            val cell = cells[i].get()
            val count = answered[i].get()
            check(count <= 1) { "place $i answered $count times" }
            check(cell != DROPPED || count == 0) { "dropped place $i was answered" }
            check(cell != LIVE || !settled) { "place $i is still waiting although its handler settled" }
        }
    }

    private companion object {
        const val PLACES = 3
        const val FREE = 0
        const val LIVE = 1
        const val ANSWERED_DONE = 2
        const val ANSWERED_ABANDONED = 3
        const val DROPPED = 4
    }
}

/**
 * Control: a ring that answers a place without looking at what became of it (no compare-and-set on the cell), so a handler that
 * settles twice answers a redelivery's place twice. MUST fail.
 */
class BlindRingOrphanModel : OrphanModel() {
    override fun ringSettle(
        place: Long,
        how: Settlement,
    ): Settle {
        answeredBlindly(place.toInt())
        return Settle.Settled
    }
}

class OrphanLincheckTest {
    @Test
    fun settleAdoptAndLinkEndAreLinearizable() =
        ModelCheckingOptions()
            .iterations(60)
            .invocationsPerIteration(2_000)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(1)
            .check(OrphanModel::class.java)

    @Test
    fun theControlThatAnswersAPlaceTwiceIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .iterations(60)
                .invocationsPerIteration(2_000)
                .threads(2)
                .actorsPerThread(3)
                .actorsBefore(1)
                .actorsAfter(1)
                .check(BlindRingOrphanModel::class.java)
        }
    }
}
