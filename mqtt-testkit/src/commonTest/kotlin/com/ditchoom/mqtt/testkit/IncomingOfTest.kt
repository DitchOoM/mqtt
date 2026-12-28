package com.ditchoom.mqtt.testkit

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.client.Incoming
import com.ditchoom.mqtt.client.Unreadable
import com.ditchoom.mqtt.client.readEach
import com.ditchoom.outcome.End
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A handler written against [Incoming] runs over [incomingOf] without a broker. */
class IncomingOfTest {
    /** The handler under test: sums what it reads. */
    private suspend fun total(incoming: Incoming<Int>): Pair<Int, End> {
        var sum = 0
        val end = incoming.readEach { sum += it }
        return sum to end
    }

    @Test
    fun aHandlerReadsTheScriptedMessagesAndTheSubscriptionThenEnds() =
        runTest {
            val (sum, end) = total(incomingOf(1, 2, 3))
            assertEquals(6, sum)
            assertSame(End.WeFinished, end)
        }

    @Test
    fun anUnreadableMessageGoesToTheHandlerThatTakesItAndTheReadingCarriesOn() =
        runTest {
            val incoming =
                incomingOf<Int> {
                    message(1)
                    unreadable("bad".toReadBuffer())
                    message(2)
                }
            val bad = ArrayList<Unreadable>()
            var sum = 0
            incoming.readEach({ bad += it }) { sum += it }
            assertEquals(3, sum)
            assertEquals(3, bad.single().size)
            assertEquals(0L, incoming.unreadable)
        }

    @Test
    fun anUnreadableMessageNobodyTakesIsCounted() =
        runTest {
            val incoming =
                incomingOf<Int> {
                    unreadable("bad".toReadBuffer())
                    message(5)
                }
            assertEquals(5, total(incoming).first)
            assertEquals(1L, incoming.unreadable)
        }

    @Test
    fun aHandlerOfIncomingFromReadsTheLevelsWithEachMessage() =
        runTest {
            val seen = ArrayList<String>()
            val end =
                incomingFromOf("kitchen" to 1, "hall" to 2).readEach { room, n -> seen += "$room=$n" }
            assertEquals(listOf("kitchen=1", "hall=2"), seen)
            assertSame(End.WeFinished, end)
        }

    @Test
    fun anUnreadableMessageOfIncomingFromGoesToItsHandler() =
        runTest {
            val incoming =
                incomingFromOf<String, Int> {
                    message("a" to 1)
                    unreadable("bad".toReadBuffer())
                    message("b" to 2)
                }
            val bad = ArrayList<Unreadable>()
            val seen = ArrayList<String>()
            incoming.readEach({ bad += it }) { room, n -> seen += "$room$n" }
            assertEquals(listOf("a1", "b2"), seen)
            assertEquals(1, bad.size)
        }
}
