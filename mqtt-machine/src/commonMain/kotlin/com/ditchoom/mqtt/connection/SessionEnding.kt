@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.mqtt.store.StoreFailure
import kotlin.concurrent.atomics.AtomicReference

/**
 * The lane's part of an app that ends its session for good. The order, which a crash at any moment leaves as the whole old session or
 * none: the store forgets the session in one record, before which nothing of the end is stored and behind which it takes nothing; once that
 * record is as durable as the store promises ([Forgot.Done]) every publish that is not over ends as "session ended", and the caller tells
 * the broker. So nobody is told that a message is never sent, and the broker is never told to forget, while the store still has a session
 * to resume. What the broker keeps when a crash comes between the two, a later client with
 * an empty store ends itself (5.0 asks for a clean start, 3.1.1 wipes a session it does not know).
 */
internal class SessionEnding(
    private val m: MqttMachines<*>,
) {
    /** What the app leaves behind, counted by the lane when the end began. */
    class Left(
        val publishes: Int,
        val unread: Int,
        val subscriptions: Int,
    )

    /** What became of the forgetting in the store. */
    sealed interface Forgot {
        /** The session is gone from the store, durably as the store promises. */
        object Done : Forgot

        /** The store stopped, [why], before it answered: it holds what it held. */
        class Stopped(
            val why: StoreFailure.AtWork,
        ) : Forgot
    }

    /** What the caller hears, once. */
    fun interface Hears {
        fun told(
            forgot: Forgot,
            left: Left,
        )
    }

    private sealed interface Step {
        /** Not asked. */
        object Idle : Step

        /** Asked by a caller, on any thread; the lane has not taken it up. */
        class Asked(
            val hears: Hears,
        ) : Step

        /** The lane counted what is left and waits for the store: the record is taken, or there was no room yet. */
        class Waiting(
            val hears: Hears,
            val left: Left,
            val taken: Taken,
        ) : Step

        object Over : Step
    }

    private enum class Taken { Not, Yes }

    private val step = AtomicReference<Step>(Step.Idle)

    /** Whether the session was forgotten (or is being): what the lane stores after it is refused. Any thread after the lane took it up. */
    val isForgotten: Boolean get() = (m.keeping as? Keeping.InStore)?.ledger?.isForgotten == true

    /** Asks for the end. Any thread; the first asks, and a second one is refused (false). */
    fun ask(hears: Hears): Boolean {
        if (!step.compareAndSet(Step.Idle, Step.Asked(hears))) return false
        m.session.laneWake.wake()
        return true
    }

    /** Lane, at the end of every pass. */
    fun pass() {
        when (val s = step.load()) {
            is Step.Asked -> begin(s.hears)
            is Step.Waiting -> if (s.taken == Taken.Not) forget(s.hears, s.left)
            Step.Idle, Step.Over -> Unit
        }
    }

    private fun begin(hears: Hears) {
        val keeping = m.keeping
        if (keeping !is Keeping.InStore) {
            // Nothing outlives the client: nothing to forget.
            step.store(Step.Over)
            hears.told(Forgot.Done, Left(m.sends.endForGood(), 0, 0))
            return
        }
        val left = Left(m.sends.unfinished(), keeping.ledger.unreadCount(), keeping.ledger.subscriptionCount)
        forget(hears, left)
    }

    private fun forget(
        hears: Hears,
        left: Left,
    ) {
        val keeping = m.keeping as Keeping.InStore
        when (val forgetting = keeping.ledger.forgetSession()) {
            Records.In.Forgetting.Taken -> step.store(Step.Waiting(hears, left, Taken.Yes))
            Records.In.Forgetting.NoRoom -> step.store(Step.Waiting(hears, left, Taken.Not))
            is Records.In.Forgetting.Stopped -> {
                step.store(Step.Over)
                hears.told(Forgot.Stopped(forgetting.why), left)
            }
        }
    }

    /** The store answered the forgetting: what the session had under way ends now that no later run finds it. Lane. */
    fun forgotten(how: Forgot) =
        forgotten(how) { left ->
            if (how === Forgot.Done) Left(m.sends.endForGood(), left.unread, left.subscriptions) else left
        }

    /** As the other, when the lane is over and its publishes have ended with it. */
    fun forgottenAfterTheEnd(how: Forgot) = forgotten(how) { it }

    private inline fun forgotten(
        how: Forgot,
        left: (Left) -> Left,
    ) {
        val s = step.load()
        if (s !is Step.Waiting) return
        step.store(Step.Over)
        s.hears.told(how, left(s.left))
    }
}
