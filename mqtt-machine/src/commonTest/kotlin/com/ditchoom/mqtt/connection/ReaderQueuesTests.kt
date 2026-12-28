@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.SessionPresent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What waits is handed to the readers that have room, each from the front of its own queue: what a message that waits for several readers
 * holds back for the others is the order of each reader's messages ([Received]).
 */
class ReaderQueuesTests {
    private val x = Readers.at(0)
    private val y = Readers.at(1)
    private val both = x + y

    /** `a` waits for x, `b` for y, `c` for both. */
    private fun readersOf(letter: Char): Readers =
        when (letter) {
            'a' -> x
            'b' -> y
            else -> both
        }

    private suspend fun open(): Process<Unit> {
        val p = Process.open(V311, window = 64)
        p.rig.live(SessionPresent.Present)
        p.rig.inbound.readers
            .name(::readersOf)
        return p
    }

    private fun pub(
        id: Int,
        text: String,
    ) = V311.publish(Delivery.atLeastOnce(PacketId.of(id)), "t/a", text)

    private fun Process<Unit>.handedLetters() =
        rig.inbound.ordered.map {
            it.second
                .takeLast(2)
                .toInt(16)
                .toChar()
        }

    private fun Process<Unit>.has(room: Readers) {
        rig.inbound.readers.room = room
        settle()
    }

    @Test
    fun aMessageForSeveralReadersWaitsBehindEachOfTheirEarlierOnes() =
        runTest {
            val p = open()
            // a1 b1 c1 a2 b2, as they come, in the order of each reader.
            for ((i, letter) in "abcab".withIndex()) {
                p.feed(pub(i + 1, "$letter"))
                p.settle()
            }
            assertEquals(emptyList(), p.handedLetters(), "nobody has room")
            p.has(y)
            assertEquals(listOf('b'), p.handedLetters(), "c waits for x's a, and y's b after it waits for c")
            p.has(x)
            assertEquals(listOf('b', 'a'), p.handedLetters(), "c needs both readers")
            p.has(both)
            assertEquals(listOf('b', 'a', 'c', 'a', 'b'), p.handedLetters(), "each reader's messages in the order they came")
        }

    @Test
    fun aReaderWithRoomIsNotLookedPastWhatWaitsForOthers() =
        runTest {
            val p = open()
            for (i in 1..200) {
                p.feed(pub(i, "a"))
                p.settle()
            }
            p.feed(pub(201, "b"))
            p.settle()
            val before = received(p).visited
            p.has(y)
            assertEquals(listOf('b'), p.handedLetters())
            val looks = received(p).visited - before
            assertEquals(true, looks <= 3, "$looks looks to hand over one message behind 200 that wait for x")
        }

    @Test
    fun aMessageThatArrivesWhileOthersWaitForItsReaderWaitsToo() =
        runTest {
            val p = open()
            p.feed(pub(1, "a"))
            p.settle()
            p.rig.inbound.readers.room = x
            p.feed(pub(2, "a"))
            p.settle()
            assertEquals(listOf('a', 'a'), p.handedLetters(), "x has room: both go, in order")
            p.rig.inbound.readers.room = Readers.None
            p.feed(pub(3, "a"))
            p.settle()
            p.has(x)
            assertEquals(listOf('a', 'a', 'a'), p.handedLetters())
        }

    private fun received(p: Process<Unit>) = (p.rig.machines.keeping as Keeping.InStore).ledger.received
}
