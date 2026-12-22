package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The lane drops a SUBSCRIBE nobody reads in one step on the table ([FilterBook.withdrawAsk]), against a reader joining and a
 * reader leaving, played one order at a time (the model check in `FilterBookLincheckTest` explores them from several threads).
 */
class FilterBookWithdrawTests {
    private val core = Mqtt(VirtualTransport(VirtualClock()), Mqtt311Connect("withdraw")).core
    private val book = FilterBook()
    private val filter = TopicFilter.of("a/b")
    private val key = filter.toString()

    private fun route(qos: QoS = QoS.AtLeastOnce): Route =
        Route(core, MqttSubscribe(filter, qos), 4, context(BufferFactory.managed()) { EncodedTopic.encode(filter) })

    @Test
    fun aReaderThatJoinsBeforeTheLaneLooksKeepsTheSubscribe() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        book.withdraw(sender)
        val joiner = route()
        assertIs<Join.Share>(book.enter(joiner, 0), "the filter still waits on the SUBSCRIBE, with no reader but this one")
        assertSame(Withdrawal.StillRead, book.withdrawAsk(key, send.asking, Heard.Never))
        assertSame(send.asking, book.snapshot().find(key).stage)
    }

    @Test
    fun aReaderThatArrivesAfterTheLaneDroppedItAsksAfresh() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        book.withdraw(sender)
        assertSame(Withdrawal.Gone, book.withdrawAsk(key, send.asking, Heard.Never))
        val late = route()
        val again = assertIs<Join.Send>(book.enter(late, 0), "nothing of the dropped SUBSCRIBE is left to join")
        assertTrue(again.asking !== send.asking)
    }

    @Test
    fun theLastReaderLeavingAfterTheLaneLookedLeavesTheSubscribeToBeWrittenAndTakenBack() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        assertSame(Withdrawal.StillRead, book.withdrawAsk(key, send.asking, Heard.Never), "the sender still reads it")
        book.withdraw(sender)
        // Written as decided; its answer finds nobody: the grant is taken back.
        assertTrue(book.grant(key, send.asking))
        assertIs<Claim.Won>(book.claim(key))
    }

    @Test
    fun aSecondLookFindsTheFilterGone() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        book.withdraw(sender)
        assertSame(Withdrawal.Gone, book.withdrawAsk(key, send.asking, Heard.Never))
        assertSame(Withdrawal.Dropped, book.withdrawAsk(key, send.asking, Heard.Never), "the filter no longer waits on it")
    }

    @Test
    fun aSubscribeTheBrokerMayHoldBecomesAnUnsubscribeNobodyCanJoin() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        book.withdraw(sender)
        val unwinding = assertIs<Withdrawal.Unwinding>(book.withdrawAsk(key, send.asking, Heard.MayHold))
        val late = route()
        val wait = assertIs<Join.Wait>(book.enter(late, 0), "a reader waits for the UNSUBSCRIBE: the broker may hold the filter")
        assertSame(unwinding.leaving.done, wait.until)
        book.left(key, unwinding.leaving)
        assertIs<Join.Send>(book.enter(late, 0))
    }

    @Test
    fun aSubscribeOfALostSessionLeavesNothingToTakeBack() {
        val sender = route()
        val send = assertIs<Join.Send>(book.enter(sender, 0))
        book.withdraw(sender)
        assertSame(Withdrawal.Gone, book.withdrawAsk(key, send.asking, Heard.NoSession))
        assertEquals(0, book.snapshot().held.size)
    }

    @Test
    fun aRaiseNobodyWantsLeavesTheFilterAsItWasForTheBrokerHoldsIt() {
        val first = route(QoS.AtMostOnce)
        val firstSend = assertIs<Join.Send>(book.enter(first, 0))
        assertTrue(book.grant(key, firstSend.asking))
        val raiser = route(QoS.AtLeastOnce)
        val raise = assertIs<Join.Send>(book.enter(raiser, 0))
        book.withdraw(first)
        book.withdraw(raiser)
        val restored = assertIs<Withdrawal.Restored>(book.withdrawAsk(key, raise.asking, Heard.Never))
        assertEquals(QoS.AtMostOnce, restored.held.qos)
        assertTrue(restored.held.routes.isEmpty())
        assertIs<Claim.Won>(book.claim(key), "nobody reads what the broker holds: it is taken back")
    }

    /** The application drops the filter after a reader's raise left it and before the raise is written: behind the UNSUBSCRIBE nothing may be written. */
    @Test
    fun aSubscribeOfADroppedFilterIsNeverWritten() {
        val first = route(QoS.AtMostOnce)
        assertTrue(book.grant(key, assertIs<Join.Send>(book.enter(first, 0)).asking))
        assertSame(DropClaim.BeingRead, book.drop(key))
        val raiser = route(QoS.AtLeastOnce)
        val raise = assertIs<Join.Send>(book.enter(raiser, 0))
        book.withdraw(first)
        book.withdraw(raiser)
        val won = assertIs<DropClaim.Won>(book.drop(key))
        assertSame(Withdrawal.Dropped, book.withdrawAsk(key, raise.asking, Heard.Never))
        assertSame(DropClaim.NotHeld, book.drop(key), "once")
        assertIs<Join.Wait>(book.enter(route(), 0), "a new reader waits for the UNSUBACK")
        book.left(key, won.leaving)
        assertSame(Held.Absent, book.snapshot().find(key))
    }
}
