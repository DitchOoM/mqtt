package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The client's filter table (M11), model checked on one filter: three readers (QoS 0, 1, 1) subscribe, leave and are
 * answered by a broker that grants or refuses, from several threads, against a broker that checks every wire step:
 *
 *  - a SUBSCRIBE reaches it only from the first reader of the filter, or from a reader raising the QoS beyond what it
 *    holds (never a second one while one is out);
 *  - a SUBSCRIBE is written (by the lane, a step of its own after the reader asked) only while somebody reads the filter:
 *    when every reader has left by then it is dropped in the same step on the table that looks, so a reader joining
 *    meanwhile is never left waiting on a SUBSCRIBE nobody sends, and one arriving after asks afresh;
 *  - no SUBSCRIBE passes an UNSUBSCRIBE that is out;
 *  - an UNSUBSCRIBE goes out once per time the filter is given up, never while a reader holds it;
 *  - when everything is answered, the broker holds the filter exactly when a reader does, at the QoS the table holds it
 *    (a refused raise leaves the filter as it was before, [Prior]), and nobody reads a filter the broker dropped.
 *
 * The controls below break one step each and MUST fail: they show these checks can see.
 */
internal open class FilterBookModel {
    protected val core: ClientCore<*, *> = SHARED_CORE
    protected val book = FilterBook()
    private val qos = arrayOf(QoS.AtMostOnce, QoS.AtLeastOnce, QoS.AtLeastOnce)
    protected val routes = Array(3) { i -> route(core, qos[i]) }
    protected val key = routes[0].key

    /** 0: not asked yet, 1: asking, 2: reads the filter, 3: gone (left, or refused). A reader leaves only after its subscribe returned. */
    protected val reading = AtomicIntegerArray(3)

    // The broker, as the wire shows it.
    private val brokerQos = AtomicInteger(NONE)
    private val subscribesOut = AtomicInteger(0)
    private val unsubscribesOut = AtomicInteger(0)
    private val unwrittenQueue = AtomicReference<List<Asked>>(emptyList())
    private val askedQueue = AtomicReference<List<Asked>>(emptyList())
    private val leavingQueue = AtomicReference<List<Stage.Leaving>>(emptyList())

    protected class Asked(
        val held: Held,
        val asking: Stage.Asking,
        val sender: Int,
    )

    @Operation
    fun subscribe(
        @Param(gen = IntGen::class, conf = "0:2") i: Int,
    ) {
        if (!reading.compareAndSet(i, 0, 1)) return
        when (val join = book.enter(routes[i], 0)) {
            is Join.Send -> {
                // Reserved and submitted, not yet written: the lane writes it in [write].
                push(unwrittenQueue, Asked(join.held, join.asking, i))
                reading.compareAndSet(i, 1, 2)
            }
            is Join.Share -> reading.compareAndSet(i, 1, 2)
            is Join.Wait -> reading.set(i, 0)
            is Join.Refused -> error("same options are never refused")
        }
    }

    @Operation
    fun leave(
        @Param(gen = IntGen::class, conf = "0:2") i: Int,
    ) {
        if (!reading.compareAndSet(i, 2, 3)) return
        book.withdraw(routes[i])
        takeBack()
    }

    /** The application drops the filter: refused while somebody reads it. A reader that comes after asks anew. */
    @Operation(nonParallelGroup = "broker")
    fun drop() {
        when (val claim = book.drop(key)) {
            DropClaim.NotHeld -> Unit
            DropClaim.BeingRead -> Unit
            is DropClaim.Won -> sendUnsubscribe(claim.leaving)
        }
    }

    /** The lane is about to write the oldest SUBSCRIBE: it goes out when somebody still reads the filter. */
    @Operation(nonParallelGroup = "broker")
    fun write() {
        val asked = pop(unwrittenQueue) ?: return
        when (val withdrawal = decide(asked)) {
            Withdrawal.StillRead -> {
                sendSubscribe(asked.held.qos)
                push(askedQueue, asked)
            }
            Withdrawal.Gone, Withdrawal.Dropped -> Unit
            is Withdrawal.Restored -> takeBack()
            is Withdrawal.Unwinding -> error("never written is never unwound: $withdrawal")
        }
    }

    /** What the lane decides for a SUBSCRIBE it is about to write: one step on the table. */
    protected open fun decide(asked: Asked): Withdrawal = book.withdrawAsk(key, asked.asking, Heard.Never)

    /** The broker answers the oldest SUBSCRIBE: granted, or refused. */
    @Operation(nonParallelGroup = "broker")
    fun answerSubscribe(granted: Boolean) {
        val asked = pop(askedQueue) ?: return
        subscribesOut.decrementAndGet()
        if (granted) {
            brokerQos.set(asked.held.qos.level)
            book.grant(key, asked.asking)
            // The sender left before taking its answer: the filter may have no reader now.
            if (reading.get(asked.sender) == 3) takeBack()
        } else {
            val refusal = book.refuse(key, asked.asking)
            if (refusal is Refusal.Dropped) {
                for (r in refusal.ended) reading.set(routes.indexOf(r), 3)
                if (refusal.kept !== Held.Absent) takeBack()
            }
        }
    }

    /** The broker answers the oldest UNSUBSCRIBE. */
    @Operation(nonParallelGroup = "broker")
    fun answerUnsubscribe() {
        // In the order they came: a SUBSCRIBE that is out was written before.
        if (askedQueue.get().isNotEmpty()) return
        val leaving = pop(leavingQueue) ?: return
        brokerQos.set(NONE)
        unsubscribesOut.decrementAndGet()
        book.left(key, leaving)
    }

    /** Everything answered (granting): then the books must agree. */
    @Validate
    fun theBrokerAndTheTableAgree() {
        while (true) {
            if (unwrittenQueue.get().isNotEmpty()) {
                write()
            } else if (askedQueue.get().isNotEmpty()) {
                answerSubscribe(true)
            } else if (leavingQueue.get().isNotEmpty()) {
                answerUnsubscribe()
            } else {
                break
            }
        }
        val readers = (0 until 3).filter { reading.get(it) == 2 }
        val held = book.snapshot().find(key)
        if (readers.isEmpty()) {
            check(held === Held.Absent) { "nobody reads $key but the table holds $held" }
            check(brokerQos.get() == NONE) { "nobody reads $key but the broker holds it at ${brokerQos.get()}" }
        } else {
            check(held !== Held.Absent && held.stage === Stage.Granted) { "readers $readers, but the table holds $held" }
            check(readers.all { i -> held.routes.any { it === routes[i] } }) { "readers $readers are not all in $held" }
            check(held.routes.size == readers.size) { "$held has readers that are gone: $readers" }
            check(brokerQos.get() == held.qos.level) { "the broker holds ${brokerQos.get()}, the table $held" }
            check(readers.maxOf { routes[it].request.qos.level } <= held.qos.level) { "a reader asked for more than $held" }
        }
    }

    // ── what leaves for the broker, checked as it goes ──────────────────────────────────────────────────────────────

    private fun sendSubscribe(asked: QoS) {
        check(unsubscribesOut.get() == 0) { "a SUBSCRIBE passed an UNSUBSCRIBE that is out" }
        check(subscribesOut.incrementAndGet() == 1) { "a second SUBSCRIBE while one is out" }
        check(asked.level > brokerQos.get()) { "SUBSCRIBE at ${asked.level} for a filter the broker holds at ${brokerQos.get()}" }
    }

    /** What the last reader leaving, or the answer to a sender that left, does: claims the filter and sends its UNSUBSCRIBE. */
    protected open fun takeBack() {
        when (val claim = book.claim(key)) {
            Claim.None -> Unit
            is Claim.Won -> sendUnsubscribe(claim.leaving)
        }
    }

    protected fun sendUnsubscribe(leaving: Stage.Leaving) {
        check(brokerQos.get() != NONE) { "UNSUBSCRIBE for a filter the broker does not hold" }
        check(unsubscribesOut.incrementAndGet() == 1) { "a second UNSUBSCRIBE while one is out" }
        push(leavingQueue, leaving)
    }

    private fun <T> push(
        queue: AtomicReference<List<T>>,
        item: T,
    ) {
        while (true) {
            val now = queue.get()
            if (queue.compareAndSet(now, now + item)) return
        }
    }

    private fun <T : Any> pop(queue: AtomicReference<List<T>>): T? {
        while (true) {
            val now = queue.get()
            if (now.isEmpty()) return null
            if (queue.compareAndSet(now, now.subList(1, now.size))) return now[0]
        }
    }

    private companion object {
        const val NONE = -1

        // Only the version's options and the routes' owner: the table under test is each model's own.
        val SHARED_CORE: ClientCore<*, *> = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("lincheck")).core

        fun route(
            core: ClientCore<*, *>,
            qos: QoS,
        ): Route =
            Route(
                core,
                MqttSubscribe(TopicFilter.of("t"), qos),
                4,
                context(BufferFactory.Default) { EncodedTopic.encode(TopicFilter.of("t")) },
            )
    }
}

/** Control: nobody takes back a filter whose readers are gone (the dropped take-back). The broker keeps it. MUST fail. */
internal class DroppedTakeBackModel : FilterBookModel() {
    override fun takeBack() = Unit
}

/**
 * Control: the lane looks at the readers and then drops the filter in a second step, as a plain read and write would. A reader
 * that joins in between is left waiting on a SUBSCRIBE nobody sends. MUST fail.
 */
internal class LooksThenDropsModel : FilterBookModel() {
    override fun decide(asked: Asked): Withdrawal {
        if (book
                .snapshot()
                .find(key)
                .routes
                .isNotEmpty()
        ) {
            return Withdrawal.StillRead
        }
        book.refuse(key, asked.asking)
        return Withdrawal.Gone
    }
}

/** Control: every reader that leaves sends an UNSUBSCRIBE, not only the last. MUST fail. */
internal class EveryLeaverUnsubscribesModel : FilterBookModel() {
    override fun takeBack() {
        sendUnsubscribe(Stage.Leaving(kotlinx.coroutines.CompletableDeferred()))
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(50)
        .invocationsPerIteration(2_000)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)

class FilterBookLincheckTest {
    @Test
    fun theBrokerSeesTheFirstSubscribeAndTheLastUnsubscribeAndAgreesWithTheTable() =
        options()
            .check(FilterBookModel::class.java)
}

class DroppedTakeBackLincheckTest {
    @Test
    fun theControlThatDropsTheTakeBackIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(DroppedTakeBackModel::class.java) }
    }
}

class LooksThenDropsLincheckTest {
    @Test
    fun theControlThatLooksAndThenDropsInTwoStepsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LooksThenDropsModel::class.java) }
    }
}

class EveryLeaverUnsubscribesLincheckTest {
    @Test
    fun theControlThatUnsubscribesFromEveryLeaverIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(EveryLeaverUnsubscribesModel::class.java) }
    }
}
