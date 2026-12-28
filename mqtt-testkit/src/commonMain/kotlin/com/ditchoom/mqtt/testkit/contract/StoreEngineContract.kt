@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MessageKey
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.Discarding
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNotOver
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.testkit.contract.StoreMediumFactory.Room
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The executable spec of [MqttStoreEngine]. A store subclasses it with a [StoreMediumFactory], which makes the storage under its engine
 * and plays what happens to it, and inherits one test per rule; the in-memory store and every durable one pass the same suite. A store
 * that promises different things for different crashes (a dead process, a power cut) subclasses it once for each.
 *
 * The crash tests are exhaustive, not random: one run counts the steps, then one run for each step dies there.
 */
@MqttEngineApi
abstract class StoreEngineContract(
    private val media: StoreMediumFactory,
) {
    private val alice = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("alice"))
    private val bob = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("bob"))

    private fun ample() = media.fresh(Room.Ample)

    private fun publish(
        entry: Long,
        text: String = "m$entry",
        session: SessionKey = alice,
        key: PublishKey = PublishKey.None,
        leaves: Leaves = Leaves.AtOnce,
    ) = Write.Opens(session, entry, EntryKind.OutboundPublish.of(key, leaves), text)

    private fun note(
        entry: Long,
        note: EntryNote,
        session: SessionKey = alice,
    ) = Write.Notes(session, entry, note)

    // ── settling and the group commit ───────────────────────────────────────────────────────────────────────────────

    @Test
    fun everythingTakenIsSettledDoneOnceInAppendOrder() =
        runTest {
            val run = StoreRun.open(ample())
            for (i in 1L..3L) run.write(publish(i))
            run.write(note(2, EntryNote.PeerHasIt))
            run.write(note(1, EntryNote.Over))
            run.write(Write.Forgets(bob))
            repeat(3) { run.commit() }
            assertEquals((0L..5L).map { it to Settlement.Done }, run.settled)
        }

    @Test
    fun onePassIsOneCommitAndAnEmptyPassIsNone() =
        runTest {
            val medium = ample()
            val run = StoreRun.open(medium)
            val before = medium.commits
            run.commit()
            assertEquals(0, medium.commits - before, "nothing was appended")
            for (i in 1L..100L) run.write(publish(i))
            run.commit()
            assertEquals(run.passes, medium.commits - before, "commits of ${run.passes} passes with 100 records")
            assertEquals((0L until 100L).toList(), run.settled.map { it.first }, "released in append order")
        }

    @Test
    fun theEngineClosesTheBytesItTookAndLeavesTheOnesItRefused() =
        runTest {
            val run = StoreRun.open(media.fresh(Room.Small))
            fill(run)
            run.commit()
            run.inputs.assertNoneLive()
        }

    // ── what is stored ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun recoverReplaysASessionInAppendOrderAndNothingOfAnother() =
        runTest {
            val run = StoreRun.open(ample())
            val writes =
                listOf(
                    Write.Opens(alice, 1, EntryKind.Subscription, "a/#"),
                    publish(1, "for bob", bob),
                    Write.Opens(alice, 2, EntryKind.InboundPublish, "two"),
                    publish(3, "three"),
                    note(3, EntryNote.PeerHasIt),
                    note(1, EntryNote.PeerHasIt, bob),
                    // The peer forgot it: the later note counts, so both come back, in this order.
                    note(3, EntryNote.Leaving),
                    note(2, EntryNote.Released),
                    note(2, EntryNote.Handled),
                    note(1, EntryNote.Dropped),
                )
            writes.forEach(run::write)
            run.commit()
            assertEquals(writes.filter { it.session == alice }, run.engine.replayed(alice))
            assertEquals(writes.filter { it.session == bob }, run.engine.replayed(bob))
            val stranger = SessionKey(BrokerEndpoint("other.test:1883"), ClientId("alice"))
            assertIs<Recovered.NothingStored>(run.engine.recover(stranger) { }, "the same client id on another broker is another session")
        }

    /** The application finds its messages again by these, also after a restart; two may have the same one. */
    @Test
    fun aMessageIsReplayedWithItsKeyAndWhetherItWasToLeaveLater() =
        runTest {
            val medium = ample()
            val writes =
                listOf(
                    publish(1, key = MessageKey("same"), leaves = Leaves.Later),
                    publish(2, key = MessageKey("same")),
                    publish(3),
                    publish(4, key = MessageKey("\u0000\u00ff")),
                    publish(5, key = MessageKey("k".repeat(MessageKey.MAX_BYTES))),
                )
            val run = StoreRun.open(medium)
            writes.forEach(run::write)
            run.commit()
            run.engine.close()
            assertEquals<List<Write>>(writes, StoreRun.open(medium).engine.replayed(alice))
        }

    @Test
    fun anEntryThatIsOverIsForgottenAndItsNumberIsFree() =
        runTest {
            val run = StoreRun.open(ample())
            run.write(publish(1, "first"))
            run.write(publish(2, "second"))
            run.write(note(1, EntryNote.PeerHasIt))
            assertFailsWith<EntryNotOver> { run.tryWrite(publish(1, "too early")) }
            run.write(note(1, EntryNote.Over))
            run.write(publish(1, "again"))
            run.commit()
            assertEquals(listOf<Write>(publish(2, "second"), publish(1, "again")), run.engine.replayed(alice))
            run.write(note(1, EntryNote.Over))
            run.write(note(2, EntryNote.Over))
            run.commit()
            assertIs<Recovered.NothingStored>(run.engine.recover(alice) { })
        }

    @Test
    fun aNoteForAnEntryThatIsNotStoredChangesNothing() =
        runTest {
            val run = StoreRun.open(ample())
            run.write(note(7, EntryNote.Handled))
            run.write(note(7, EntryNote.Over))
            run.write(publish(1, "for bob", bob))
            run.write(note(1, EntryNote.Over))
            run.commit()
            assertEquals(4, run.done, "each is settled")
            assertIs<Recovered.NothingStored>(run.engine.recover(alice) { })
            assertEquals(listOf<Write>(publish(1, "for bob", bob)), run.engine.replayed(bob))
        }

    @Test
    fun forgetEndsASessionAndNoOther() =
        runTest {
            val run = StoreRun.open(ample())
            run.write(publish(1, "old"))
            run.write(publish(1, "for bob", bob))
            run.commit()
            run.write(publish(2, "old too"))
            run.write(Write.Forgets(alice))
            run.write(publish(1, "new"))
            run.commit()
            assertEquals(listOf<Write>(publish(1, "new")), run.engine.replayed(alice))
            assertEquals(listOf<Write>(publish(1, "for bob", bob)), run.engine.replayed(bob))
        }

    @Test
    fun aQueueIsLookedAtWhileItIsUsed() =
        runTest {
            val run = StoreRun.open(ample())
            run.write(publish(1, "one"))
            run.write(publish(2, "two"))
            run.commit()
            run.write(note(1, EntryNote.Over))
            run.write(publish(3, "three"))
            assertEquals(listOf<Write>(publish(1, "one"), publish(2, "two")), run.engine.replayed(alice), "only what is committed")
            run.commit()
            assertEquals(listOf<Write>(publish(2, "two"), publish(3, "three")), run.engine.replayed(alice))
            repeat(2) { assertEquals("two", run.engine.text(alice, EntryNumber(2)), "reading takes nothing away") }
            assertIs<StoreRead.Gone>(run.engine.read(alice, EntryNumber(1)) { fail("it is over") })
            assertIs<StoreRead.Gone>(run.engine.read(bob, EntryNumber(2)) { fail("it is another session's") })
        }

    // ── one owner ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aSecondOwnerIsRefusedAtOnceUntilTheFirstOneCloses() =
        runTest {
            val factory = ample().restart(StoreFate.lives())
            val open = suspend { factory.open { _, _ -> Settle.Settled } }
            val first = assertIs<StoreOpening.Opened>(open())
            repeat(2) { assertEquals(StoreFailure.InUse, assertIs<StoreOpening.Refused>(open()).why) }
            assertIs<StoreState.Working>(first.engine.state, "the first owner keeps it")
            first.engine.close()
            assertIs<StoreOpening.Opened>(open()).engine.close()
        }

    /** The application gives a session up that it cannot open: one of several, whole, and never under somebody who has the store open. */
    @Test
    fun aDiscardedSessionIsGoneAndNoOther() =
        runTest {
            val medium = ample()
            val run = StoreRun.open(medium)
            for (i in 1L..3L) run.write(publish(i))
            run.write(publish(1, "for bob", bob))
            run.commit()
            run.engine.close()
            val next = medium.restart(StoreFate.lives())
            val owner = assertIs<StoreOpening.Opened>(next.open { _, _ -> Settle.Settled })
            assertEquals(StoreFailure.InUse, assertIs<Discarding.Refused>(next.discard(alice)).why, "while it is open")
            assertEquals(3, owner.engine.replayed(alice).size, "and nothing was changed")
            owner.engine.close()
            assertIs<Discarding.Done>(next.discard(alice))
            assertIs<Discarding.Done>(next.discard(alice), "one that is not there")
            val after = StoreRun.open(medium)
            assertIs<Recovered.NothingStored>(after.engine.recover(alice) { }, "nothing is left")
            assertEquals(listOf(publish(1, "for bob", bob)), after.engine.replayed(bob))
        }

    @Test
    fun closeCommitsWhatWasAppendedAndNothingIsTakenAfterIt() =
        runTest {
            val medium = ample()
            val run = StoreRun.open(medium)
            run.write(publish(1))
            run.engine.close()
            assertEquals(listOf(0L to Settlement.Done), run.settled)
            assertEquals(StoreFailure.Closed, assertIs<Append.Stopped>(run.tryWrite(publish(2))).why)
            assertEquals(StoreFailure.Closed, assertIs<Append.Stopped>(run.tryWrite(note(1, EntryNote.Over))).why)
            run.inputs.assertNoneLive()
            assertEquals(listOf<Write>(publish(1)), StoreRun.open(medium).engine.replayed(alice))
        }

    // ── a store that is full ────────────────────────────────────────────────────────────────────────────────────────

    /** Appends until the store is full; answers the entry it refused. */
    private fun fill(run: StoreRun): Long {
        for (i in 1L..LIMIT) {
            when (val answer = run.tryWrite(publish(i))) {
                Append.Taken -> Unit
                is Append.StoreFull -> return i
                is Append.Stopped -> fail("a full store works on, but it stopped: ${answer.why}")
                Append.PassFull -> {
                    run.endOfPass()
                    when (run.tryWrite(publish(i))) {
                        Append.Taken -> Unit
                        is Append.StoreFull -> return i
                        else -> fail("the first append of a pass was not taken, and the store is not full")
                    }
                }
            }
        }
        fail("a small medium was not full after $LIMIT messages")
    }

    @Test
    fun aFullStoreTakesNoMessageLosesNoneAndCanEmptyItself() =
        runTest {
            val run = StoreRun.open(media.fresh(Room.Small))
            val refused = fill(run)
            assertTrue(refused > 4, "a small medium holds at least 4 messages, not ${refused - 1}")
            run.commit()
            assertEquals((1 until refused).map { publish(it) }, run.engine.replayed(alice), "everything taken before is stored")
            assertIs<StoreState.Working>(run.engine.state)
            for (i in 1 until refused) run.write(note(i, EntryNote.PeerHasIt))
            for (i in 1 until refused) run.write(note(i, EntryNote.Over))
            run.commit()
            assertIs<Recovered.NothingStored>(run.engine.recover(alice) { })
            assertEquals(refused, fill(run), "the room is back")
        }

    /** What a client warns by before the store is full: messages of every session, not the small records; and it falls once an end is committed. */
    @Test
    fun theFillSaysWhatIsHeldAgainstTheBounds() =
        runTest {
            val medium = media.fresh(Room.Small)
            val run = StoreRun.open(medium)

            fun fill() = run.engine.fill
            assertEquals(0L to 0L, fill().entries to fill().bytes, "an empty store")
            val refused = fill(run)
            run.commit()
            val full = fill()
            assertEquals(refused - 1, full.entries, "entries held")
            assertTrue(full.bytes > 0, "bytes held")
            assertTrue(full.entries <= full.bounds.entries && full.bytes <= full.bounds.bytes, "within its bounds: $full")
            small.forEachIndexed { i, kind -> run.write(Write.Opens(bob, 1L + i, kind, textOf(kind))) }
            run.commit()
            assertEquals(full.entries to full.bytes, fill().entries to fill().bytes, "the small records are not counted")
            for (i in 1 until refused) run.write(note(i, EntryNote.Over))
            run.commit()
            assertEquals(0L to 0L, fill().entries to fill().bytes, "everything is over")
        }

    /** Every kind a full store takes. [textOf] does not compile when one is missing there. */
    private val small = listOf(EntryKind.Session, EntryKind.Subscription, EntryKind.HandledIdentifier, EntryKind.SentIdentifier)

    private fun textOf(kind: EntryKind.Small): String =
        when (kind) {
            EntryKind.Session -> "s"
            EntryKind.Subscription -> "a/".repeat(2_000) + "#"
            EntryKind.HandledIdentifier, EntryKind.SentIdentifier -> "id"
        }

    /** They let a full store be emptied: without them nothing received could be acknowledged, and nobody could subscribe to read it. */
    @Test
    fun aFullStoreTakesTheSmallRecords() =
        runTest {
            val run = StoreRun.open(media.fresh(Room.Small))
            val refused = fill(run)
            run.commit()
            repeat(20) { round ->
                small.forEachIndexed { i, kind ->
                    val answer = run.tryWrite(Write.Opens(alice, refused + 1L + round * small.size + i, kind, textOf(kind)))
                    assertIs<Append.Taken>(answer, "$kind in a full store")
                    run.commit()
                }
            }
            assertEquals(refused.toInt() - 1 + 20 * small.size, run.engine.replayed(alice).size)
        }

    // ── crashes ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Every kind of record, several passes, two sessions, numbers used again. */
    private val script: List<List<Write>> =
        listOf(
            listOf(Write.Opens(alice, 1, EntryKind.Subscription, "a/#"), publish(2), publish(1, "for bob", bob)),
            listOf(note(2, EntryNote.PeerHasIt), Write.Opens(alice, 3, EntryKind.InboundPublish, "three"), note(2, EntryNote.Over)),
            listOf(publish(2, "two again"), note(3, EntryNote.Handled), note(3, EntryNote.Released), note(3, EntryNote.Over)),
            listOf(Write.Forgets(bob), publish(1, "bob anew", bob), note(1, EntryNote.Over)),
            listOf(Write.Opens(alice, 4, EntryKind.Session, "s"), Write.Opens(alice, 5, EntryKind.HandledIdentifier, "7")),
            listOf(Write.Opens(alice, 6, EntryKind.SentIdentifier, "8"), note(5, EntryNote.Over)),
            listOf(publish(7, key = MessageKey("order-7"), leaves = Leaves.Later), publish(8, key = MessageKey(""))),
            listOf(note(7, EntryNote.Leaving), publish(9, key = MessageKey("k".repeat(MessageKey.MAX_BYTES)))),
        )

    private suspend fun play(run: StoreRun) {
        for (pass in script) {
            pass.forEach(run::write)
            run.commit()
        }
        run.engine.close()
    }

    /** Opens [medium] again: it must hold a beginning of what [before] appended, with everything it was told is stored. */
    private suspend fun assertABeginning(
        medium: StoreMedium,
        before: StoreRun,
        at: String,
        survives: Survives,
    ) {
        val engine = StoreRun.open(medium).engine
        val held = engine.replayed(alice) to engine.replayed(bob)
        val least = if (survives == Survives.EverythingSettled) before.done else 0
        val beginnings = (least..before.taken.size).map { n -> before.taken.take(n) }
        if (beginnings.none { replayOf(it, alice) to replayOf(it, bob) == held }) {
            fail("$at: the store holds $held, which is not what the first $least to ${before.taken.size} of these leave: ${before.taken}")
        }
        engine.close()
    }

    @Test
    fun aCrashAtAnyStepLeavesABeginningWithEverythingThatWasSettled() =
        runTest {
            val alive = StoreFate.lives()
            play(StoreRun.open(ample(), alive))
            for (step in 1..alive.steps) {
                val medium = ample()
                val run = RunUntilDeath(medium, StoreFate.dies(step))
                run.play(::play)
                run.ifOpened { assertABeginning(medium, it, "died at step $step of ${alive.steps}", medium.survives) }
            }
        }

    @Test
    fun aCrashWhileOpeningLosesNothing() =
        runTest {
            suspend fun written() =
                ample().also { medium ->
                    val run = StoreRun.open(medium)
                    script.first().forEach(run::write)
                    run.commit()
                }
            val medium = written()
            val held = StoreRun.open(medium).engine.replayed(alice)
            val alive = StoreFate.lives()
            StoreRun.open(medium, alive).engine.replayed(alice)
            for (step in 1..alive.steps) {
                val again = written()
                RunUntilDeath(again, StoreFate.dies(step)).play { it.engine.replayed(alice) }
                assertEquals(held, StoreRun.open(again).engine.replayed(alice), "died at step $step of opening")
            }
        }

    /** See [exchangesSurvive]. For a medium that loses what was settled no store can keep this promise, and none is asked to. */
    @Test
    fun aQos2MessageIsNeitherLostNorRepeatedByACrashAtAnyStep() =
        runTest {
            if (ample().survives == Survives.ABeginning) return@runTest
            val alive = StoreFate.lives()
            exchangesSurvive(ample(), alive, alice, "no crash")
            for (step in 1..alive.steps) {
                exchangesSurvive(ample(), StoreFate.dies(step), alice, "died at step $step of ${alive.steps}")
            }
        }

    // ── storage that fails ──────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aFailedStorageStopsTheStoreForGoodAndNothingUnstoredIsCalledStored() =
        runTest {
            val works = StoreFate.lives()
            play(StoreRun.open(ample(), works))
            assertTrue(works.storageSteps > 0, "the medium never asked StoreFate.step: nothing can fail or be cut")
            for (step in 1..works.storageSteps) {
                val medium = ample()
                val at = "the storage failed from step $step of ${works.storageSteps} on"
                val run = RunUntilDeath(medium, StoreFate.storageFails(step))
                run.play(::playUntilStopped)
                run.ifOpened { failedFor(it, at) }
                run.ifOpened { assertABeginning(medium, it, at, medium.survives) }
            }
        }

    private suspend fun playUntilStopped(run: StoreRun) {
        for (pass in script) {
            for (write in pass) {
                if (run.tryWrite(write) is Append.PassFull) {
                    run.endOfPass()
                    val _ = run.tryWrite(write)
                }
            }
            run.commit()
        }
    }

    private suspend fun failedFor(
        run: StoreRun,
        at: String,
    ) {
        if (run.settled.size == run.taken.size && run.settled.all { it.second == Settlement.Done } &&
            run.engine.state is StoreState.Working
        ) {
            // Only closing needed the storage from this step on.
            run.engine.close()
            return
        }
        val stopped = assertIs<StoreState.Stopped>(run.engine.state, "$at: the store says so")
        assertIs<StoreFailure.StorageFailed>(stopped.why, at)
        assertEquals(run.taken.indices.map { it.toLong() }, run.settled.map { it.first }, "$at: every place is settled once, in order")
        assertTrue(run.settled.drop(run.done).none { it.second == Settlement.Done }, "$at: Done after Abandoned: ${run.settled}")
        val settled = run.settled.size
        repeat(2) {
            assertEquals(stopped.why, assertIs<Append.Stopped>(run.tryWrite(publish(90)), at).why, "$at: one reason, again and again")
            assertEquals(stopped.why, assertIs<Append.Stopped>(run.tryWrite(note(1, EntryNote.Over)), at).why)
            run.commit()
        }
        assertEquals(settled, run.settled.size, "$at: a stopped store settles nothing more")
        run.inputs.assertNoneLive()
        run.engine.close()
    }

    private companion object {
        const val LIMIT = 4096L
    }
}

/** One process that may die, or be refused by a storage that fails, at any point of its life. */
private class RunUntilDeath(
    private val medium: StoreMedium,
    private val fate: StoreFate,
) {
    private sealed interface Life {
        object NotOpened : Life

        class Opened(
            val run: StoreRun,
        ) : Life
    }

    private var life: Life = Life.NotOpened

    suspend fun play(block: suspend (StoreRun) -> Unit) {
        try {
            when (val opening = StoreRun.opening(medium, fate)) {
                is StoreRun.Opening.Opened -> {
                    life = Life.Opened(opening.run)
                    block(opening.run)
                }
                is StoreRun.Opening.Refused -> assertIs<StoreFailure.StorageFailed>(opening.why, "an empty store was refused")
            }
        } catch (_: ProcessDied) {
            // What is left of it is on the medium.
        }
    }

    suspend fun ifOpened(block: suspend (StoreRun) -> Unit) {
        when (val now = life) {
            Life.NotOpened -> Unit
            is Life.Opened -> block(now.run)
        }
    }
}
