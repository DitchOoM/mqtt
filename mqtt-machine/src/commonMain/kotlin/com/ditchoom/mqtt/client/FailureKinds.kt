package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.outcome.FailureKind

/**
 * The kind of a publish that did not get its answer. A publish that never left, or that the broker refused, has the kind of what ended it.
 * One that may have arrived ([PublishResult.SentNoAck]) or that the store still holds ([PublishResult.StillStored]) says [FailureKind.Declined]:
 * a kind that invites no second try, because sending it again duplicates it. What really happened is the result's to say.
 */
internal fun PublishResult.Unacked.failureKind(): FailureKind =
    when (this) {
        is PublishResult.Refused -> code.kind
        is PublishResult.NotSent -> why.kind
        is PublishResult.SentNoAck -> FailureKind.declined
        is PublishResult.StillStored -> FailureKind.declined
    }

/** The kind of a store that was not opened. */
internal fun StoreFailure.Refusal.failureKind(): FailureKind =
    when (this) {
        StoreFailure.InUse -> FailureKind.busy
        is StoreFailure.NewerFormat, is StoreFailure.OtherVersion -> FailureKind.declined
        is StoreFailure.Damaged, is StoreFailure.StorageFailed -> FailureKind.unexpected
        StoreFailure.SessionNotKept, StoreFailure.NoClientId, is StoreFailure.OverLimits -> FailureKind.wrongCall
    }

/** The kind of a store that stopped. */
internal fun StoreFailure.AtWork.failureKind(): FailureKind =
    when (this) {
        is StoreFailure.Damaged, is StoreFailure.StorageFailed -> FailureKind.unexpected
        StoreFailure.Closed -> FailureKind.stopped
    }
