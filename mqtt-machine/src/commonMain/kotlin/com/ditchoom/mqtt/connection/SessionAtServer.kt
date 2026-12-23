@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.LentTopicName
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.PeerRules
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Unretired
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration

/** What the broker may hold of this client, as far as the client can know. Lane only, over all links. */
internal class SessionAtServer(
    private val m: MqttMachines<*>,
) {
    private val wire = m.wire

    /** Whether a link of this client was ever accepted: until one was, this client holds no state a broker could be keeping for it. */
    internal var accepted: Accepted = Accepted.Never
        private set

    /** The Clean Start the next CONNECT asks for: the policy's first one until a link is accepted, then its later one, [SessionStart.Clean] after a CONNACK that contradicted what we hold. */
    internal var connectStart: SessionStart = wire.firstStart
        private set

    /** A link was accepted: the session is as the CONNACK said, and the next CONNECT asks as configured. */
    internal fun accept() {
        accepted = Accepted.Once
        atBroker = if (wire.outlivesLink(connectStart)) AtBroker.MayHold else AtBroker.Nothing
        connectStart = wire.laterStart
        val keeping = m.keeping
        if (keeping is Keeping.InStore) keeping.ledger.begin()
    }

    /** The session an earlier process of this client left in the store is this client's own: it is asked for as on any later link, and the server may say it is present. */
    internal fun resumesAnEarlierRun() {
        accepted = Accepted.Once
        atBroker = AtBroker.MayHold
        connectStart = wire.laterStart
    }

    /** A CONNACK said Session Present for a session we do not hold: the next CONNECT starts clean ([MQTT-3.2.2-4]). */
    internal fun startOver() {
        atBroker = AtBroker.MayHold
        connectStart = SessionStart.Clean
    }

    internal enum class Accepted { Never, Once }

    /**
     * Whether the server may hold QoS 2 identifiers of this session that this client has lost track of (it took over a session it holds
     * nothing of), so that PUBREL for each is owed before any is used again.
     */
    internal sealed interface Release {
        object None : Release

        /** Owed; [failed] links ended before every PUBREL was answered. */
        class Owed(
            val failed: Int,
        ) : Release
    }

    internal var release: Release = Release.None
        private set

    /** A CONNACK said Session Present for a session this client holds nothing of, and it is taken over: the identifiers are released first. */
    internal fun owesRelease() {
        if (release === Release.None) release = Release.Owed(0)
    }

    /** Every identifier is released, or the server holds no session: nothing is owed. */
    internal fun released() {
        release = Release.None
    }

    /** What a link that ended during the release means. */
    internal enum class Tried { Again, GaveUp }

    /**
     * A link ended while PUBREL was written and not all answered. The next link owes it again; after [MAX_RELEASE_TRIES] in a row the
     * QoS 2 publishes that wait are ended (the session is kept, never wiped for this) and the count starts again for later ones.
     */
    internal fun releaseInterrupted(): Tried =
        when (val owed = release) {
            Release.None -> Tried.Again
            is Release.Owed ->
                if (owed.failed + 1 >= MAX_RELEASE_TRIES) {
                    release = Release.Owed(0)
                    Tried.GaveUp
                } else {
                    release = Release.Owed(owed.failed + 1)
                    Tried.Again
                }
        }

    /** How many links in a row end unanswered before the QoS 2 publishes that wait are ended. */
    internal val releaseTries: Int get() = MAX_RELEASE_TRIES

    /** What the broker holds of this client id once the link is gone, as far as this client can know. */
    internal enum class AtBroker {
        Nothing,

        /** A CONNECT that asked for a session to be kept was written, or a CONNACK said that one is present. */
        MayHold,

        /** As [MayHold], and an orderly DISCONNECT said to keep it no longer (5.0, Session Expiry Interval 0). */
        ToldToForget,
    }

    internal var atBroker: AtBroker = AtBroker.Nothing
        private set
    private var beforeConnect: AtBroker = AtBroker.Nothing

    /** Whether the last link that came up ended with our DISCONNECT. */
    internal enum class Goodbye { NotSaid, Said }

    internal var goodbye: Goodbye = Goodbye.NotSaid

    /** The CONNECT is written: from here on the broker may have it, CONNACK or not. */
    internal fun connecting() {
        beforeConnect = atBroker
        if (wire.outlivesLink(connectStart)) atBroker = AtBroker.MayHold
    }

    /** A CONNACK refused the CONNECT: it made no session, and what there was before it is unchanged. */
    internal fun refused() {
        atBroker = beforeConnect
    }

    /** Our orderly DISCONNECT is written on a link that was accepted. */
    internal fun saidGoodbye(session: SessionWord = SessionWord.Plan) {
        goodbye = Goodbye.Said
        val forgets =
            wire.forgetting == Forgetting.InDisconnect || (session == SessionWord.Ends && wire.endsSessionBy == Forgetting.InDisconnect)
        if (atBroker == AtBroker.MayHold && forgets) atBroker = AtBroker.ToldToForget
    }

    /** Whether the broker may hold a session because this client asked, by its own choice, for one that is kept. */
    internal fun keptAsAsked(): Boolean = wire.forgetting == Forgetting.Never && wire.outlivesLink(wire.laterStart)

    private companion object {
        const val MAX_RELEASE_TRIES = 2
    }
}
