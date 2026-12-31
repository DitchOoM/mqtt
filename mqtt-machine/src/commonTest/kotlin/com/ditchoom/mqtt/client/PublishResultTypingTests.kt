package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.v5.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * What a call may answer is decided by what was passed in. Without a store the answer has three cases, and a `when` over them needs no
 * `else`: the compiler checks it here, so a fourth case on [PublishResult.Settled] stops this file compiling. Only a store adds
 * [PublishResult.QueuedInStore].
 */
class PublishResultTypingTests {
    private fun settled(result: PublishResult.Settled): String =
        when (result) {
            is PublishResult.Acked -> "acked"
            is PublishResult.SentNoAck -> "sent, no answer"
            is PublishResult.Failed -> "failed"
        }

    private fun withStore(result: PublishResult): String =
        when (result) {
            is PublishResult.Acked -> "acked"
            is PublishResult.SentNoAck -> "sent, no answer"
            is PublishResult.Failed -> "failed"
            is PublishResult.QueuedInStore -> "queued in the store"
        }

    @Test
    fun withoutAStoreThreeCasesAreAllThereIsAndSentNoAckIsNoFailure() {
        assertEquals("acked", settled(PublishResult.acked(AckReason.NoCode)))
        assertIs<PublishResult.Settled>(PublishResult.sentNoAck(SessionDiscarded))
        assertIs<PublishResult.Unacked>(PublishResult.sentNoAck(SessionDiscarded))
        assertIs<PublishResult.Settled>(PublishResult.failed(PublishRefused(ReasonCode.QuotaExceeded)))
        assertFalse(PublishResult.sentNoAck(SessionDiscarded) is PublishResult.Failed)
        assertEquals("sent, no answer", settled(PublishResult.sentNoAck(SessionDiscarded)))
    }

    @Test
    fun aStoreAddsQueuedInStoreAndOnlyAStoreDoes() {
        val queued = PublishResult.queuedInStore(SessionDiscarded)
        assertEquals("queued in the store", withStore(queued))
        assertFalse(queued is PublishResult.Settled)
    }

    @Test
    fun aClientWithoutAStoreThatMeetsQueuedInStoreSaysSoAtOnce() {
        assertFailsWith<IllegalStateException> { ResultShape.Unstored.of(PublishResult.queuedInStore(SessionDiscarded)) }
        assertIs<PublishResult.QueuedInStore>(ResultShape.Stored.of(PublishResult.queuedInStore(SessionDiscarded)))
    }

    @Test
    fun aBrokersRefusalIsAFailureThatNamesTheCode() {
        val failed = assertIs<PublishResult.Failed>(PublishResult.failed(PublishRefused(ReasonCode.QuotaExceeded)))
        assertIs<PublishRefused>(failed.why)
    }
}
