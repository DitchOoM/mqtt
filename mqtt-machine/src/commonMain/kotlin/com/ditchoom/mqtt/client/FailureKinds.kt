package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.v311.ConnectReturnCode
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.WireCode

/**
 * The kind of a publish that did not get its answer. A publish that never left, or that the broker refused, has the kind of what ended it.
 * One that may have arrived ([PublishResult.SentNoAck]) or that the store still holds ([PublishResult.StillStored]) says [FailureKind.Declined]:
 * a kind that invites no second try, because sending it again duplicates it. What really happened is the result's to say.
 */
internal fun PublishResult.Unacked.failureKind(): FailureKind =
    when (this) {
        is PublishResult.Refused -> code.refusalKind()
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

/**
 * What a server's refusal with this code asks of the caller: a login (5.0 0x86, 0x87, 0x8C; 3.1.1 4 and 5), time ([FailureKind.Busy]: 0x89,
 * 0x96, 0x97, 0x9F), a server that is not there ([FailureKind.NoConnection]: 0x88, 0x8B; 3.1.1 3), a server that broke the protocol or says
 * we did ([FailureKind.PeerBroken]: 0x81, 0x82, 0x91 to 0x94), and for every other failure code a no ([FailureKind.Declined]), so that a
 * banned client does not dial for ever. Of a refusal only: the kind of a server's DISCONNECT ([com.ditchoom.outcome.End.PeerClosed]) is the
 * code's own, which asks for a new link as before.
 */
internal fun WireCode.refusalKind(): FailureKind =
    when (this) {
        is ReasonCode -> reasonRefusalKind(raw)
        is ConnectReturnCode -> returnRefusalKind(raw)
        else -> kind
    }

private fun reasonRefusalKind(raw: Int): FailureKind =
    when (raw) {
        0x86, 0x87, 0x8C -> FailureKind.loginNeeded
        0x88, 0x8B -> FailureKind.noConnection
        0x89, 0x96, 0x97, 0x9F -> FailureKind.busy
        0x81, 0x82, 0x91, 0x92, 0x93, 0x94 -> FailureKind.peerBroken
        else -> if (raw >= 0x80) FailureKind.declined else FailureKind.noConnection
    }

private fun returnRefusalKind(raw: Int): FailureKind =
    when (raw) {
        1, 2 -> FailureKind.declined
        3 -> FailureKind.noConnection
        4, 5 -> FailureKind.loginNeeded
        else -> if (raw == 0) FailureKind.noConnection else FailureKind.peerBroken
    }
