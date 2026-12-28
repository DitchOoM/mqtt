@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.testkit.contract.StoreEngineContract
import com.ditchoom.mqtt.testkit.contract.Survives
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every rule of [StoreEngineContract] can fail: each broken engine breaks the rule named, and the suite says so. (JVM only:
 * the suite's tests return a platform test result elsewhere.)
 */
class StoreEngineContractRedTest {
    private fun fails(
        around: Around,
        says: String,
        rule: StoreEngineContract.() -> Unit,
    ) {
        val suite = object : StoreEngineContract(InMemoryMedium.of(around = around)) {}
        val message = assertFailsWith<AssertionError> { suite.rule() }.message.orEmpty()
        println("RED $message")
        assertTrue(says in message, "the failure explains itself with '$says': $message")
    }

    @Test
    fun anEngineThatNeverSettles() = fails(BrokenStoreEngines.neverSettles, "Done") { everythingTakenIsSettledDoneOnceInAppendOrder() }

    @Test
    fun anEngineThatSettlesTwice() = fails(BrokenStoreEngines.settlesTwice, "Done") { everythingTakenIsSettledDoneOnceInAppendOrder() }

    @Test
    fun anEngineThatSettlesInReverse() =
        fails(BrokenStoreEngines.settlesInReverse, "append order") { onePassIsOneCommitAndAnEmptyPassIsNone() }

    @Test
    fun anEngineThatCommitsEachRecord() =
        fails(BrokenStoreEngines.commitsEachRecord, "commits of 1 passes with 100 records") { onePassIsOneCommitAndAnEmptyPassIsNone() }

    @Test
    fun anEngineThatLeaksTheBytes() =
        fails(BrokenStoreEngines.leaksTheBytes, "") { theEngineClosesTheBytesItTookAndLeavesTheOnesItRefused() }

    @Test
    fun anEngineThatClosesTheBytesAfterItSettled() =
        fails(BrokenStoreEngines.closesTooLate, "bytes are open") { everythingTakenIsSettledDoneOnceInAppendOrder() }

    @Test
    fun anEngineThatMixesSessions() =
        fails(BrokenStoreEngines.mixesSessions, "") { recoverReplaysASessionInAppendOrderAndNothingOfAnother() }

    @Test
    fun anEngineThatReplaysNewestFirst() =
        fails(BrokenStoreEngines.replaysNewestFirst, "") { recoverReplaysASessionInAppendOrderAndNothingOfAnother() }

    @Test
    fun anEngineThatRefusesNotesWhenFull() =
        fails(BrokenStoreEngines.refusesNotesWhenFull, "was answered PassFull") { aFullStoreTakesNoMessageLosesNoneAndCanEmptyItself() }

    @Test
    fun anEngineThatRefusesSmallRecordsWhenFull() =
        fails(BrokenStoreEngines.refusesSmallRecordsWhenFull, "in a full store") { aFullStoreTakesTheSmallRecords() }

    @Test
    fun anEngineThatRefusesSubscriptionsWhenFull() =
        fails(BrokenStoreEngines.refusesSubscriptionsWhenFull, "Subscription in a full store") { aFullStoreTakesTheSmallRecords() }

    @Test
    fun anEngineThatReplaysOnlyTheFirstNote() =
        fails(BrokenStoreEngines.replaysOnlyTheFirstNote, "") { recoverReplaysASessionInAppendOrderAndNothingOfAnother() }

    @Test
    fun anEngineWhoseFillNeverFalls() =
        fails(BrokenStoreEngines.fillNeverFalls, "everything is over") { theFillSaysWhatIsHeldAgainstTheBounds() }

    @Test
    fun anEngineThatOpensForEverybody() =
        fails(BrokenStoreEngines.opensForEverybody, "") { aSecondOwnerIsRefusedAtOnceUntilTheFirstOneCloses() }

    @Test
    fun anEngineThatSaysStoredBeforeTheCommitLeavesLessThanItSaid() =
        fails(BrokenStoreEngines.settlesBeforeTheCommit, "died at step") { aCrashAtAnyStepLeavesABeginningWithEverythingThatWasSettled() }

    /** The bug of a PUBLISH that leaves before its record: a packet identifier the broker holds is used again. */
    @Test
    fun anEngineThatSaysStoredBeforeTheCommitLosesAMessage() =
        fails(BrokenStoreEngines.settlesBeforeTheCommit, "died at step") { aQos2MessageIsNeitherLostNorRepeatedByACrashAtAnyStep() }

    /** The PUBLISH is sent again after PUBREL, and the broker delivers it twice. */
    @Test
    fun anEngineThatLosesPubRec() =
        fails(
            BrokenStoreEngines.forgetsTheNote(EntryNote.PeerHasIt),
            "died at step",
        ) { aQos2MessageIsNeitherLostNorRepeatedByACrashAtAnyStep() }

    /** The next message under the identifier is taken for a repetition, and dropped. */
    @Test
    fun anEngineThatLosesPubRel() =
        fails(
            BrokenStoreEngines.forgetsTheNote(EntryNote.Released),
            "died at step",
        ) { aQos2MessageIsNeitherLostNorRepeatedByACrashAtAnyStep() }

    @Test
    fun anEngineThatLosesHandled() =
        fails(
            BrokenStoreEngines.forgetsTheNote(EntryNote.Handled),
            "died at step",
        ) { aQos2MessageIsNeitherLostNorRepeatedByACrashAtAnyStep() }

    @Test
    fun anEngineThatHidesAFailure() =
        fails(BrokenStoreEngines.hidesAFailure, "the storage failed from step") {
            aFailedStorageStopsTheStoreForGoodAndNothingUnstoredIsCalledStored()
        }

    /** The control: the same store as above without a defect, and a medium that keeps only a beginning. */
    @Test
    fun aMediumThatKeepsOnlyABeginningIsHeldToThatAndNoMore() {
        val lessThanItSaid = InMemoryMedium.of(around = BrokenStoreEngines.settlesBeforeTheCommit, survives = Survives.ABeginning)
        object : StoreEngineContract(lessThanItSaid) {}.aCrashAtAnyStepLeavesABeginningWithEverythingThatWasSettled()
    }
}
