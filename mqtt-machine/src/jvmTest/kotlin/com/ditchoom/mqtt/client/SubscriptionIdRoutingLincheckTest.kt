package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * M12: the lane routes a PUBLISH by the Subscription Identifiers it carries while callers subscribe and unsubscribe from
 * other threads (MQTT 5.0 §3.8.2.1.2, §3.3.2.3.8). Model checked: three readers of two filters enter, are granted and leave, as
 * [FilterBook] does, against a lane that looks identifiers up the way `ClientCore.deliver` does, in a snapshot read once:
 *
 *  - a lookup reaches only readers of the filter that held that identifier at some time (identifiers are never mixed up);
 *  - a reader whose `withdraw` returned before the lookup began is not reached by it;
 *  - at the end the table holds every identifier once.
 *
 * The control below remembers what it first found for an identifier; it is played in the order that breaks it (a reader leaves between two lookups) and MUST fail.
 */
internal open class SubscriptionIdRoutingModel {
    protected val core: ClientCore<*, *> = SHARED
    protected val book = FilterBook()
    private val filters = arrayOf(TopicFilter.of("a/#"), TopicFilter.of("a/+/c"))
    protected val routes = Array(3) { i -> route(core, filters[if (i < 2) 0 else 1]) }

    /** 0 not entered, 1 entering, 2 reads, 3 left. */
    private val reading = AtomicIntegerArray(3)

    /** 1 once reader i's `withdraw` returned. */
    private val withdrawn = AtomicIntegerArray(3)

    /** Every (identifier, filter key) the table ever assigned, logged as the assignment is made. */
    private val assigned = ConcurrentLinkedQueue<Pair<Int, String>>()

    /** What each lookup reached: the identifier, and the keys of the routes. */
    private val reached = ConcurrentLinkedQueue<Pair<Int, List<String>>>()

    @Operation
    fun subscribe(
        @Param(gen = IntGen::class, conf = "0:2") i: Int,
    ) {
        if (!reading.compareAndSet(i, 0, 1)) return
        when (val join = book.enter(routes[i], core.heldOptions(routes[i].request))) {
            is Join.Send -> {
                assigned.add(join.held.id to join.held.key)
                book.grant(join.held.key, join.asking)
                reading.set(i, 2)
            }
            is Join.Share -> reading.set(i, 2)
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
        withdrawn.set(i, 1)
        val claim = book.claim(routes[i].key)
        if (claim is Claim.Won) book.left(routes[i].key, claim.leaving)
    }

    /** The lane routing a PUBLISH that carries identifier [id]. */
    @Operation(nonParallelGroup = "lane")
    fun route(
        @Param(gen = IntGen::class, conf = "1:2") id: Int,
    ) {
        val gone = BooleanArray(3) { withdrawn.get(it) == 1 }
        val hit = lookup(id)
        for (r in hit) {
            val i = routes.indexOfFirst { it === r }
            check(!gone[i]) { "route $i had left before the lookup of $id began, and was reached" }
        }
        reached.add(id to hit.map { it.key })
    }

    protected open fun lookup(id: Int): Array<Route> = book.snapshot().byId(id).routes

    @Validate
    fun identifiersAreNeverMixedUp() {
        for ((id, keys) in reached) {
            for (key in keys) check(id to key in assigned) { "identifier $id reached a reader of $key, which never held it" }
        }
        val ids = book.snapshot().held.map { it.id }
        check(ids.size == ids.toSet().size) { "two filters hold one identifier: $ids" }
        for (h in book.snapshot().held) check(book.snapshot().byId(h.id) === h) { "lookup of ${h.id} does not find $h" }
    }

    private companion object {
        val SHARED: ClientCore<*, *> = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("lincheck-ids")).core

        fun route(
            core: ClientCore<*, *>,
            filter: TopicFilter,
        ): Route =
            Route(
                core,
                MqttSubscribe(filter, QoS.AtLeastOnce),
                4,
                context(BufferFactory.Default) { EncodedTopic.encode(filter) },
            )
    }
}

/** Control: the lane remembers the readers it first found for an identifier instead of looking again. MUST fail. */
internal class StaleLookupRoutingModel : SubscriptionIdRoutingModel() {
    private val remembered = java.util.concurrent.ConcurrentHashMap<Int, Array<Route>>()

    override fun lookup(id: Int): Array<Route> {
        val now = book.snapshot().byId(id).routes
        if (now.isNotEmpty()) remembered.putIfAbsent(id, now)
        return remembered[id] ?: now
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(20)
        .invocationsPerIteration(1_000)
        .threads(2)
        .actorsPerThread(3)
        .actorsBefore(0)
        .actorsAfter(0)

class SubscriptionIdRoutingLincheckTest {
    @Test
    fun aLookupByIdentifierSeesOnlyReadersOfThatFilterAndNoneThatHadLeft() = options().check(SubscriptionIdRoutingModel::class.java)

    /** The order the control needs, played by hand: the reader subscribes, a lookup finds it, it leaves, the lookup is made again. */
    private fun SubscriptionIdRoutingModel.leaveBetweenTwoLookups() {
        subscribe(0)
        route(1)
        leave(0)
        route(1)
        identifiersAreNeverMixedUp()
    }

    @Test
    fun theOrderThatLeavesBetweenTwoLookupsIsFineWhenEachLookupLooksAgain() = SubscriptionIdRoutingModel().leaveBetweenTwoLookups()

    @Test
    fun theControlThatRemembersAnEarlierLookupIsCaughtInThatOrder() {
        assertFailsWith<IllegalStateException> { StaleLookupRoutingModel().leaveBetweenTwoLookups() }
    }
}
