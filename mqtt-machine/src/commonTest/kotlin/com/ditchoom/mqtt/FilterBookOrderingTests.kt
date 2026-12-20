package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.core.EncodedTopic
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.sync.Semaphore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The orders the table's compare-and-set steps must survive, played one step at a time (the model checks in
 * `FilterBookLincheckTest` explore the same steps from several threads).
 */
class FilterBookOrderingTests {
    private val core = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("order")).core
    private val book = FilterBook()
    private val filter = TopicFilter.of("a/b")
    private val key = filter.toString()

    private fun route(qos: QoS): Route =
        Route(core, MqttSubscribe(filter, qos), 4, context(BufferFactory.managed()) { EncodedTopic.encode(filter) })

    private fun enter(route: Route): Join = book.enter(route, core.heldOptions(route.request))

    private fun granted(route: Route): Route {
        val send = assertIs<Join.Send>(enter(route))
        assertTrue(book.grant(key, send.asking))
        return route
    }

    @Test
    fun aReaderArrivingBetweenTheClaimAndTheAnswerWaitsForItAndIsAskedAfterwards() {
        val a = granted(route(QoS.AtLeastOnce))
        book.withdraw(a)
        val won = assertIs<Claim.Won>(book.claim(key))
        val b = route(QoS.AtLeastOnce)
        val wait = assertIs<Join.Wait>(enter(b))
        assertSame(won.leaving.done, wait.until, "it waits for the UNSUBSCRIBE's answer")
        assertEquals(
            0,
            book
                .snapshot()
                .find(key)
                .routes.size,
            "and is not in the table meanwhile",
        )
        book.left(key, won.leaving)
        assertTrue(wait.until.isCompleted)
        assertIs<Join.Send>(enter(b), "after the answer it is the first reader of a fresh subscription")
    }

    @Test
    fun twoLastReadersLeavingTogetherClaimTheFilterOnce() {
        val a = granted(route(QoS.AtLeastOnce))
        val b = route(QoS.AtLeastOnce)
        assertIs<Join.Share>(enter(b))
        book.withdraw(a)
        assertEquals(Claim.None, book.claim(key), "b still reads it")
        book.withdraw(b)
        assertIs<Claim.Won>(book.claim(key))
        assertEquals(Claim.None, book.claim(key), "the filter is claimed once")
    }

    @Test
    fun aRefusedRaiseLeavesTheFilterAsItWasForTheReadersThatHeldIt() {
        val a = granted(route(QoS.AtMostOnce))
        val c = route(QoS.AtMostOnce)
        assertIs<Join.Share>(enter(c))
        val id = book.snapshot().find(key).id
        val raise = assertIs<Join.Send>(enter(route(QoS.ExactlyOnce)))
        assertEquals(QoS.ExactlyOnce, book.snapshot().find(key).qos)
        val dropped = assertIs<Refusal.Dropped>(book.refuse(key, raise.asking))
        assertEquals(1, dropped.ended.size, "only the raiser is refused")
        val held = book.snapshot().find(key)
        assertSame(dropped.kept, held)
        assertEquals(QoS.AtMostOnce, held.qos)
        assertSame(Stage.Granted, held.stage)
        assertSame(Prior.None, held.prior)
        assertEquals(id, held.id, "the same identifier")
        assertEquals(setOf(a, c), held.routes.toSet())
    }

    @Test
    fun aRefusedRaiseWhoseOtherReadersLeftMeanwhileLeavesAFilterToTakeBack() {
        val a = granted(route(QoS.AtMostOnce))
        val raise = assertIs<Join.Send>(enter(route(QoS.ExactlyOnce)))
        book.withdraw(a)
        val dropped = assertIs<Refusal.Dropped>(book.refuse(key, raise.asking))
        assertTrue(dropped.kept.routes.isEmpty())
        assertIs<Claim.Won>(book.claim(key), "nobody reads what the broker still holds: it is taken back")
    }

    @Test
    fun aGrantForASenderThatLeftLeavesAFilterToTakeBack() {
        val a = route(QoS.AtLeastOnce)
        val send = assertIs<Join.Send>(enter(a))
        book.withdraw(a)
        assertEquals(Claim.None, book.claim(key), "not granted yet: nothing to take back")
        assertTrue(book.grant(key, send.asking))
        assertIs<Claim.Won>(book.claim(key))
    }

    @Test
    fun anAnswerForASubscribeTheFilterNoLongerWaitsOnChangesNothing() {
        val a = route(QoS.AtLeastOnce)
        val send = assertIs<Join.Send>(enter(a))
        assertTrue(book.grant(key, send.asking))
        val before = book.snapshot()
        assertFalse(book.grant(key, send.asking), "already answered")
        assertEquals(Refusal.Nothing, book.refuse(key, send.asking))
        assertSame(before, book.snapshot())
    }
}

/** Work owed a caller's place, one step at a time. */
class OwedOrderingTests {
    private val places = Semaphore(1)
    private val started = ArrayList<Int>()
    private val owed = Owed<Int>(places) { started += it }

    @Test
    fun workOwedWithAPlaceFreeRunsAtOnceHoldingIt() {
        owed.owe(1)
        assertEquals(listOf(1), started)
        assertFalse(places.tryAcquire(), "the work holds the place")
    }

    @Test
    fun workOwedWithNoPlaceFreeWaitsAndRunsOnceWhenOneIsGivenBack() {
        assertTrue(places.tryAcquire())
        owed.owe(1)
        owed.owe(2)
        assertEquals(emptyList(), started)
        owed.release()
        assertEquals(listOf(1), started, "one place, one piece of work, in the order owed")
        owed.release()
        assertEquals(listOf(1, 2), started)
        owed.release()
        assertTrue(places.tryAcquire(), "nothing waits: the place is free")
    }

    @Test
    fun aPlaceGivenBackWithNothingOwedStaysFree() {
        assertTrue(places.tryAcquire())
        owed.release()
        assertEquals(emptyList(), started)
        assertTrue(places.tryAcquire())
    }

    @Test
    fun whatWaitsWhenTheSessionEndsIsHandedBack() {
        assertTrue(places.tryAcquire())
        owed.owe(7)
        assertEquals(listOf(7), owed.takeAll())
        owed.release()
        assertEquals(emptyList(), started, "nothing is left to run")
    }
}
