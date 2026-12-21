@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.testkit.contract.ClientContract
import com.ditchoom.sansio.testkit.ContractViolation
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Every added rule of [ClientContract] can fail: a client with one deliberate defect breaks the rule named. */
class ClientContractRedTest {
    private fun suite(handler: Handler) = object : ClientContract(ProtocolVersion.V311, existingClient(V311, handler)) {}

    private fun suite5(handler: Handler) = object : ClientContract(ProtocolVersion.V5, existingClient(V5, handler)) {}

    @Test
    fun aHandlerThatNeverFinishesAPlaceSendsNoAcknowledgements() {
        assertFailsWith<AssertionError> { suite(Handler.NeverSettles).acknowledgementsLeaveInArrivalOrder() }
        assertFailsWith<AssertionError> { suite5(Handler.NeverSettles).acknowledgementsLeaveInArrivalOrder() }
    }

    @Test
    fun aHandlerThatSeesNothingFailsTheDeliveryRule() {
        assertFailsWith<AssertionError> { suite(Handler.ReportsNothing).everyPublishReachesTheHandlerOnceInArrivalOrder() }
        assertFailsWith<AssertionError> { suite5(Handler.ReportsNothing).everyPublishReachesTheHandlerOnceInArrivalOrder() }
    }

    @Test
    fun aHandlerThatNeverClosesWhatItKeptFailsTheLeakGate() {
        assertFailsWith<ContractViolation> { suite(Handler.LeaksKept).inboundIsReadForwardAtEverySplit() }
        assertFailsWith<ContractViolation> { suite5(Handler.LeaksKept).inboundIsReadForwardAtEverySplit() }
    }

    @Test
    fun theFaithfulEngineStillPasses() {
        suite(Handler.Faithful).run {
            acknowledgementsLeaveInArrivalOrder()
            everyPublishReachesTheHandlerOnceInArrivalOrder()
            inboundIsReadForwardAtEverySplit()
        }
    }
}
