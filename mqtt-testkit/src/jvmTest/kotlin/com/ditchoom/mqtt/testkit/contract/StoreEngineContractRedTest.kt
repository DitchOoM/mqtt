@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Every rule of [StoreEngineContract] can fail: each broken engine breaks the rule named, and the suite says so. (JVM only:
 * the suite's recovery tests return a platform test result elsewhere.)
 */
class StoreEngineContractRedTest {
    private fun suite(factory: MqttStoreEngineFactory) = object : StoreEngineContract(factory) {}

    @Test
    fun anEngineThatNeverSettlesFailsTheSettleRule() {
        assertFailsWith<AssertionError> {
            suite(
                BrokenStoreEngines.neverSettles,
            ).everyTakenAppendIsSettledDoneOnceInAppendOrderByTheEndOfThePass()
        }
    }

    @Test
    fun anEngineThatSettlesTwiceFailsTheExactlyOnceRule() {
        assertFailsWith<AssertionError> { suite(BrokenStoreEngines.settlesTwice).aPlaceIsSettledExactlyOnce() }
    }

    @Test
    fun anEngineThatAbandonsWhatItStoredFailsTheDoneRule() {
        assertFailsWith<AssertionError> {
            suite(BrokenStoreEngines.abandonsWhatItStored).everyTakenAppendIsSettledDoneOnceInAppendOrderByTheEndOfThePass()
        }
    }

    @Test
    fun anEngineThatSettlesInReverseFailsTheOrderRule() {
        assertFailsWith<AssertionError> {
            suite(BrokenStoreEngines.settlesInReverse).everyTakenAppendIsSettledDoneOnceInAppendOrderByTheEndOfThePass()
        }
    }

    @Test
    fun anEngineThatLeaksTheBytesFailsTheCloseRule() {
        assertFailsWith<AssertionError> { suite(BrokenStoreEngines.leaksTheBytes).theEngineClosesTheBytesItTookOver() }
    }

    @Test
    fun anEngineThatMixesSessionsFailsTheIsolationRule() {
        assertFailsWith<AssertionError> {
            suite(
                BrokenStoreEngines.mixesSessions,
            ).recoverReplaysASessionsRecordsInAppendOrderAndNothingOfAnother()
        }
    }

    @Test
    fun anEngineThatReplaysNewestFirstFailsTheReplayOrderRule() {
        assertFailsWith<AssertionError> { suite(BrokenStoreEngines.replaysNewestFirst).everyKindRoundTrips() }
    }

    @Test
    fun anEngineThatTakesWhatItAnsweredFullFailsTheBackpressureRule() {
        assertFailsWith<AssertionError> { suite(BrokenStoreEngines.fullButTakesIt).fullTakesNothingAndSettlesNothing() }
    }

    @Test
    fun anEngineThatAlwaysReportsReplayedFailsTheRecoveredRule() {
        assertFailsWith<AssertionError> { suite(BrokenStoreEngines.alwaysReplayed).recoverCountsWhatItReplayedAndSaysWhenThereIsNothing() }
    }

    @Test
    fun theControlPasses() {
        val control =
            MqttStoreEngineFactory { settler ->
                com.ditchoom.mqtt.store
                    .InMemoryStoreEngine(settler, BufferFactory.managed())
            }
        suite(control).run {
            aPlaceIsSettledExactlyOnce()
            theEngineClosesTheBytesItTookOver()
            everyKindRoundTrips()
        }
    }
}
