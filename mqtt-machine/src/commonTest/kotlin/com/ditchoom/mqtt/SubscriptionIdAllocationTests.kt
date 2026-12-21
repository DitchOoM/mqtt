package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.core.EncodedTopic
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * How the client hands out Subscription Identifiers (M12): 1 to 268,435,455 (MQTT 5.0 §3.8.2.1.2), one per broker filter,
 * counting up so a retired one is not reused soon, never one a held filter still has. The table's lookup by identifier is
 * what a routed PUBLISH costs (§3.3.4: the identifiers it carries).
 */
class SubscriptionIdAllocationTests {
    private val core = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("ids")).core
    private val book = FilterBook()

    private fun route(filter: String): Route {
        val f = TopicFilter.of(filter)
        return Route(core, MqttSubscribe(f, QoS.AtLeastOnce), 4, context(BufferFactory.managed()) { EncodedTopic.encode(f) })
    }

    /** Subscribes [filter] as its first reader and has it granted; the filter's [Held]. */
    private fun granted(filter: String): Held {
        val r = route(filter)
        val send = assertIs<Join.Send>(book.enter(r, core.heldOptions(r.request)))
        assertTrue(book.grant(r.key, send.asking))
        return book.snapshot().find(r.key)
    }

    /** The last reader leaves and the UNSUBSCRIBE is answered: the filter's identifier is free. */
    private fun retire(held: Held) {
        val route = held.routes.single()
        book.withdraw(route)
        book.left(held.key, assertIs<Claim.Won>(book.claim(held.key)).leaving)
    }

    @Test
    fun identifiersCountUpFromOneAndEachFilterHasItsOwn() {
        val a = granted("a/#")
        val b = granted("b/#")
        val c = granted("c/#")
        assertEquals(listOf(1, 2, 3), listOf(a.id, b.id, c.id))
        assertSame(a, book.snapshot().byId(1))
        assertSame(c, book.snapshot().byId(3))
    }

    @Test
    fun theLargestIdentifierIsFollowedByOneAgain() {
        book.resumeIdsAt(FilterBook.MAX_SUBSCRIPTION_ID - 1)
        val last = granted("a/#")
        val first = granted("b/#")
        assertEquals(268_435_455, last.id, "§3.8.2.1.2: the top of the range is a valid identifier")
        assertEquals(1, first.id, "and the next one wraps to 1, never 0 and never past the top")
        assertSame(last, book.snapshot().byId(268_435_455))
    }

    @Test
    fun noIdentifierIsOutsideTheRangeWhateverTheCounterHolds() {
        for (start in listOf(
            -1,
            0,
            1,
            Int.MAX_VALUE - 1,
            FilterBook.MAX_SUBSCRIPTION_ID - 1,
            FilterBook.MAX_SUBSCRIPTION_ID,
            Int.MIN_VALUE,
        )) {
            val fresh = FilterBook()
            fresh.resumeIdsAt(start)
            val r = route("t/$start")
            val send = assertIs<Join.Send>(fresh.enter(r, core.heldOptions(r.request)))
            assertTrue(send.held.id in 1..FilterBook.MAX_SUBSCRIPTION_ID, "counter $start gave ${send.held.id}")
        }
    }

    @Test
    fun anIdentifierAHeldFilterHasIsSkippedWhenTheCounterComesBackToIt() {
        val a = granted("a/#")
        val b = granted("b/#")
        assertEquals(listOf(1, 2), listOf(a.id, b.id))
        // The counter wraps all the way round (268 million subscribes later): it reaches the two in use.
        book.resumeIdsAt(0)
        val c = granted("c/#")
        assertEquals(3, c.id, "1 and 2 belong to held filters")
        assertNotEquals(a.id, c.id)
        assertSame(a, book.snapshot().byId(1))
        assertSame(b, book.snapshot().byId(2))
    }

    @Test
    fun anIdentifierIsFreeAgainOnceItsFilterIsUnsubscribedAndMayBeReused() {
        val a = granted("a/#")
        granted("b/#")
        retire(a)
        assertSame(Held.Absent, book.snapshot().byId(1), "the lookup no longer finds the retired filter")
        book.resumeIdsAt(0)
        val again = granted("c/#")
        assertEquals(1, again.id, "the counter came back to 1, which is free")
        assertSame(again, book.snapshot().byId(1))
    }

    @Test
    fun aFilterAsksAgainWithTheSameIdentifierWhileItIsHeld() {
        val a = granted("a/#")
        val r = route("a/#")
        val share = assertIs<Join.Share>(book.enter(r, core.heldOptions(r.request)))
        assertEquals(a.id, share.held.id, "a second reader of a filter holds the broker's one subscription: one identifier")
    }

    @Test
    fun aLookupOfAnIdentifierNoFilterHasFindsNoReaders() {
        granted("a/#")
        val none = book.snapshot().byId(7)
        assertSame(Held.Absent, none)
        assertEquals(0, none.routes.size)
        assertSame(Held.Absent, book.snapshot().byId(FilterBook.MAX_SUBSCRIPTION_ID))
    }
}
