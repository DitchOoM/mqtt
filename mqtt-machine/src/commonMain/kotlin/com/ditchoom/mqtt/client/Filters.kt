package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.StoredSubscription
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/*
 * What the client holds at the broker, and who reads it. The broker keeps one subscription per exact filter string
 * (5.0 §3.8.4: a SUBSCRIBE for a held filter replaces it), so the client keeps one [Held] per filter and counts its local
 * readers (M11, the "FilterCount"): only the first reader's SUBSCRIBE and the last reader's UNSUBSCRIBE reach the wire.
 * 5.0 also gives each [Held] one Subscription Identifier (M12), so an inbound PUBLISH is routed by the identifiers it
 * carries, a table lookup, instead of matching its topic against every reader's filter.
 *
 * The table is an immutable snapshot swapped by compare-and-set: callers change it from any thread, the lane reads it.
 */

/** How the SUBSCRIBE a [Held] waits on ended. */
internal sealed interface AskResult {
    /** The server granted the filter; [code] is the QoS it granted. */
    class Granted(
        val code: Int,
    ) : AskResult

    /** The server refused the filter with the SUBACK [code] (0x80 or more). */
    class Refused(
        val code: Int,
    ) : AskResult

    /** The SUBSCRIBE did not get an answer: the session ended for [failure]. */
    class Failed(
        val failure: Failure,
    ) : AskResult

    /** Nobody read the filter when the SUBSCRIBE was about to be written (again): it was dropped, or its filter is taken back. */
    object Withdrawn : AskResult
}

/** Where a [Held] is in its life at the broker. */
internal sealed interface Stage {
    /** A SUBSCRIBE is out; [ask] completes when its answer is in. Readers that join wait on it. */
    class Asking(
        val ask: CompletableDeferred<AskResult>,
    ) : Stage

    /** The server holds the filter. */
    object Granted : Stage

    /** The last reader left: an UNSUBSCRIBE is out, and [done] completes when it is answered. A new reader waits for it. */
    class Leaving(
        val done: CompletableDeferred<Unit>,
    ) : Stage
}

/** Whether a filter an earlier process subscribed has found its reader in this one. */
internal sealed interface Reader {
    /** It has, or the filter is this process's own. */
    object Came : Reader

    /** Not yet. The server holds the filter, or is asked for it again: messages for it are expected, and [matcher] finds them. */
    class Expected(
        val matcher: EncodedTopic,
    ) : Reader
}

/** What a [Held] was before the SUBSCRIBE that raised its QoS, so a refusal can put it back. */
internal sealed interface Prior {
    object None : Prior

    class Was(
        val held: Held,
    ) : Prior
}

/**
 * One broker subscription: [filter] at [qos] (the highest any reader asked for) with [options], read by [routes]. [id] is
 * its Subscription Identifier (5.0; unused on 3.1.1). Immutable: a change is a new [Held] in a new table.
 */
internal class Held(
    val filter: TopicFilter,
    val options: Int,
    val id: Int,
    val qos: QoS,
    val stage: Stage,
    val routes: Array<Route>,
    val prior: Prior,
    /** The QoS the server granted (its SUBACK); [qos], the one asked for, until the SUBACK is read. Every reader of the filter sees this one. */
    val granted: QoS = qos,
    val reader: Reader = Reader.Came,
) {
    val key: String = filter.toString()

    /** Whether somebody reads it, or it is held for a reader who has not come yet. */
    val isWanted: Boolean get() = routes.isNotEmpty() || reader is Reader.Expected

    /** Whether its reader is expected and it matches the topic at [at], [length] bytes of [bytes]. Lane. */
    fun expects(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = reader is Reader.Expected && reader.matcher.matchesValidated(bytes, at, length)

    /** Whether the SUBSCRIBE that is out was asked for by readers of this process, who come to an expected filter. */
    private val isAskedByReaders: Boolean get() = prior is Prior.Was && prior.held.reader is Reader.Expected

    /** Granted: whoever asked for an expected filter has come. */
    fun granted(granted: QoS): Held =
        Held(filter, options, id, qos, Stage.Granted, routes, Prior.None, granted, if (isAskedByReaders) Reader.Came else reader)

    /** An expected filter, asked for as [route] wants it. The identifier stays: messages the server queued name it. */
    fun asked(
        route: Route,
        options: Int,
        asking: Stage.Asking,
    ): Held = Held(filter, options, id, route.request.qos, asking, arrayOf(route), Prior.Was(this), route.request.qos, reader)

    fun with(
        stage: Stage = this.stage,
        routes: Array<Route> = this.routes,
        qos: QoS = this.qos,
        prior: Prior = this.prior,
        granted: QoS = this.granted,
    ): Held = Held(filter, options, id, qos, stage, routes, prior, granted, reader)

    fun plus(route: Route): Held = with(routes = routes + route)

    fun minus(route: Route): Held = with(routes = routes.filter { it !== route }.toTypedArray())

    override fun toString(): String = "Held($key, $qos, id $id, ${routes.size} readers)"

    companion object {
        /** What a lookup that finds nothing answers: no filter, no readers. */
        val Absent: Held =
            Held(
                TopicFilter.of("#"),
                0,
                0,
                QoS.AtMostOnce,
                Stage.Granted,
                emptyArray(),
                Prior.None,
            )
    }
}

/**
 * The [Held]s of one client, by filter and by Subscription Identifier, and every reader once. A lookup by identifier
 * probes a preallocated open-addressed array: it allocates nothing, which is why a routed PUBLISH costs no bytes.
 */
internal class FilterTable private constructor(
    val held: Array<Held>,
    /** Every reader of every filter, for matching a PUBLISH that names no identifier. */
    val routes: Array<Route>,
    /** Those of them messages go to: a filter whose reader is [Reader.Expected] has none until the server granted it. */
    val present: Array<Route>,
    /** The filters whose reader is [Reader.Expected]. */
    val expected: Array<Held>,
    private val slots: Array<Held>,
) {
    private val mask = slots.size - 1

    fun find(key: String): Held {
        for (h in held) if (h.key == key) return h
        return Held.Absent
    }

    /** The [Held] with Subscription Identifier [id], or [Held.Absent]. Allocates nothing. */
    fun byId(id: Int): Held {
        var i = (id * GOLDEN) ushr 7 and mask
        while (true) {
            val h = slots[i]
            if (h === Held.Absent || h.id == id) return h
            i = (i + 1) and mask
        }
    }

    fun inUse(id: Int): Boolean = byId(id) !== Held.Absent

    /** This table with [old] (or nothing, for [Held.Absent]) replaced by [new] (or removed, for [Held.Absent]). */
    fun swap(
        old: Held,
        new: Held,
    ): FilterTable {
        val rest = held.filter { it !== old }
        return of(if (new === Held.Absent) rest else rest + new)
    }

    companion object {
        private const val GOLDEN = -1640531535

        val Empty: FilterTable = of(emptyList())

        private fun of(held: List<Held>): FilterTable {
            var size = 4
            while (size < held.size * 2) size *= 2
            val slots = Array(size) { Held.Absent }
            val mask = size - 1
            for (h in held) {
                var i = (h.id * GOLDEN) ushr 7 and mask
                while (slots[i] !== Held.Absent) i = (i + 1) and mask
                slots[i] = h
            }
            val expected = held.filter { it.reader is Reader.Expected }.toTypedArray()
            val routes = held.flatMap { it.routes.asList() }.toTypedArray()
            val present =
                if (expected.isEmpty()) {
                    routes
                } else {
                    held.filter { it.reader === Reader.Came }.flatMap { it.routes.asList() }.toTypedArray()
                }
            return FilterTable(held.toTypedArray(), routes, present, expected, slots)
        }
    }
}

/** Whose place an UNSUBSCRIBE the client sends on its own uses: a caller's place, which it frees when the UNSUBSCRIBE is over. */
internal sealed interface Place {
    /** The caller already holds a place and keeps it for the UNSUBSCRIBE. */
    object Kept : Place

    /** None is held: the UNSUBSCRIBE waits for a caller's place to be free (see [Owed]). */
    object Wanted : Place
}

/** How a reader that wants a filter is let in. */
internal sealed interface Join {
    /** The first reader of the filter, or one raising its QoS: it sends the SUBSCRIBE that [asking] waits on. */
    class Send(
        val held: Held,
        val asking: Stage.Asking,
    ) : Join

    /** Joins [held]: granted already, or asked and waiting for its answer. Nothing is sent. */
    class Share(
        val held: Held,
    ) : Join

    /** Waits for [until], then asks again: the filter is being given up, or a lower-QoS SUBSCRIBE is still out. */
    class Wait(
        val until: Job,
    ) : Join

    class Refused(
        val failure: MqttRejected,
    ) : Join
}

/** What the last reader leaving a filter holds: the UNSUBSCRIBE it must send, or nothing. */
internal sealed interface Claim {
    object None : Claim

    class Won(
        val filter: TopicFilter,
        val leaving: Stage.Leaving,
    ) : Claim
}

/** What the application's drop of a kept filter found. */
internal sealed interface DropClaim {
    /** No filter of that name is held, or it is being given up already. */
    object NotHeld : DropClaim

    /** Somebody reads it. */
    object BeingRead : DropClaim

    /** [held] is leaving, and the caller owes the UNSUBSCRIBE that [leaving] waits on. */
    class Won(
        val held: Held,
        val leaving: Stage.Leaving,
    ) : DropClaim
}

/** What the broker can have heard of a SUBSCRIBE the lane is about to write (again). */
internal sealed interface Heard {
    /** It was never written. */
    object Never : Heard

    /** It was written on a lost link and the broker kept the session: it may have been taken in. */
    object MayHold : Heard

    /** The broker started a fresh session: it holds nothing of this filter, whether the SUBSCRIBE was written or not. */
    object NoSession : Heard
}

/** What dropping a SUBSCRIBE nobody reads any more did to its filter. */
internal sealed interface Withdrawal {
    /** Somebody reads the filter: write it. */
    object StillRead : Withdrawal

    /** The filter does not wait on this SUBSCRIBE any more: it was dropped ([FilterBook.drop]), and whoever did that undoes what the broker holds. */
    object Dropped : Withdrawal

    /** The filter is out of the table, and the broker holds nothing for it: nothing to undo. */
    object Gone : Withdrawal

    /** A raise nobody wants: the filter is held again as it was before, which the broker holds (its readers are gone). */
    class Restored(
        val held: Held,
    ) : Withdrawal

    /** The broker may hold [filter]: it is leaving, and the caller owes the UNSUBSCRIBE that [leaving] waits on. */
    class Unwinding(
        val filter: TopicFilter,
        val leaving: Stage.Leaving,
    ) : Withdrawal
}

/** What a failed SUBSCRIBE did to its filter. */
internal sealed interface Refusal {
    /** [asking] is not what the filter waits on (any more): nothing changed. */
    object Nothing : Refusal

    /** [ended] are the readers the SUBSCRIBE was for; [kept] is the filter as held again (a raise that failed), or [Held.Absent]. */
    class Dropped(
        val ended: List<Route>,
        val kept: Held,
    ) : Refusal
}

/**
 * The client's [FilterTable] and every change to it: each one is a compare-and-set of a new snapshot, any thread, with no
 * I/O. What goes to the wire follows from what a change returns ([Join], [Claim], [Refusal]), so the broker sees a
 * SUBSCRIBE only from a filter's first reader (or a reader raising its QoS) and an UNSUBSCRIBE only from its last, and
 * never a SUBSCRIBE of a filter whose UNSUBSCRIBE is out.
 */
internal class FilterBook {
    private val table = AtomicReference(FilterTable.Empty)
    private val nextId = AtomicInt(0)

    /** Tests: the next identifier follows [n], to reach the end of the range and the ones in use without 268 million subscribes. */
    internal fun resumeIdsAt(n: Int) = nextId.store(n)

    fun snapshot(): FilterTable = table.load()

    /** Before the first reader: what an earlier process left subscribed, each filter granted and its reader expected. */
    fun restore(
        subscriptions: List<StoredSubscription>,
        /** What that process dropped, and the server may still hold. */
        dropped: List<StoredSubscription>,
    ) {
        for (s in dropped) {
            val leaving = Stage.Leaving(CompletableDeferred())
            val held = Held(s.filter, s.options, s.id, s.qos, leaving, emptyArray(), Prior.None)
            table.store(table.load().swap(Held.Absent, held))
            if (nextId.load() < s.id) nextId.store(s.id)
        }
        for (s in subscriptions) {
            val matcher = context(BufferFactory.managed()) { EncodedTopic.encode(s.filter.withoutShare()) }
            val held =
                Held(s.filter, s.options, s.id, s.qos, Stage.Granted, emptyArray(), Prior.None, s.qos, Reader.Expected(matcher))
            table.store(table.load().swap(Held.Absent, held))
            if (nextId.load() < s.id) nextId.store(s.id)
        }
    }

    /** The end of the run: the table as it was, and nothing in it any more. */
    fun takeAll(): FilterTable = table.exchange(FilterTable.Empty)

    /** Puts [route] in the table, as its filter's first reader or as one more. */
    fun enter(
        route: Route,
        options: Int,
    ): Join {
        while (true) {
            val now = table.load()
            val held = now.find(route.key)
            val step = admit(now, held, route, options)
            if (table.compareAndSet(now, step.table)) return step.join
        }
    }

    private class Step(
        val table: FilterTable,
        val join: Join,
    )

    private fun admit(
        now: FilterTable,
        held: Held,
        route: Route,
        options: Int,
    ): Step {
        val request = route.request
        if (held === Held.Absent) {
            val asking = Stage.Asking(CompletableDeferred())
            val fresh = Held(request.filter, options, freeId(now), request.qos, asking, arrayOf(route), Prior.None)
            return Step(now.swap(Held.Absent, fresh), Join.Send(fresh, asking))
        }
        val stage = held.stage
        if (stage is Stage.Leaving) return Step(now, Join.Wait(stage.done))
        if (held.reader is Reader.Expected && held.routes.isEmpty()) {
            // Always asked for anew, also as it was: whether the server ever took the SUBSCRIBE of the earlier process is not known.
            if (stage is Stage.Asking) return Step(now, Join.Wait(stage.ask))
            val asking = Stage.Asking(CompletableDeferred())
            val asked = held.asked(route, options, asking)
            return Step(now.swap(held, asked), Join.Send(asked, asking))
        }
        if (held.options != options) return Step(now, Join.Refused(FilterHeldWithOtherOptions(request.filter)))
        val joined = held.plus(route)
        val covered = request.qos.level <= held.qos.level
        return when (stage) {
            is Stage.Asking -> if (covered) Step(now.swap(held, joined), Join.Share(joined)) else Step(now, Join.Wait(stage.ask))
            Stage.Granted ->
                if (covered) {
                    Step(now.swap(held, joined), Join.Share(joined))
                } else {
                    // The broker keeps one subscription per filter: asking again at the higher QoS replaces it.
                    val asking = Stage.Asking(CompletableDeferred())
                    val raised = joined.with(stage = asking, qos = request.qos, prior = Prior.Was(held.with(prior = Prior.None)))
                    Step(now.swap(held, raised), Join.Send(raised, asking))
                }
            is Stage.Leaving -> Step(now, Join.Wait(stage.done))
        }
    }

    /** An identifier no [Held] of [now] has, 1 to 268,435,455 (§3.8.2.1.2), counting up so a retired one is not reused soon. */
    private fun freeId(now: FilterTable): Int {
        while (true) {
            val id = ((nextId.incrementAndFetch() - 1) and Int.MAX_VALUE) % MAX_SUBSCRIPTION_ID + 1
            if (!now.inUse(id)) return id
        }
    }

    /** [route] is no reader of its filter any more. */
    fun withdraw(route: Route) {
        while (true) {
            val now = table.load()
            val held = now.find(route.key)
            if (held.routes.none { it === route }) return
            if (table.compareAndSet(now, now.swap(held, held.minus(route)))) return
        }
    }

    /**
     * Takes [key]'s filter for leaving when it is granted and no reader is left: exactly one caller wins, and a reader that
     * comes after waits for the UNSUBSCRIBE to be answered.
     */
    fun claim(key: String): Claim {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held === Held.Absent || held.isWanted || held.stage !== Stage.Granted) return Claim.None
            val leaving = Stage.Leaving(CompletableDeferred())
            if (table.compareAndSet(now, now.swap(held, held.with(stage = leaving)))) return Claim.Won(held.filter, leaving)
        }
    }

    /**
     * The application drops [key]'s filter, which nobody reads. A SUBSCRIBE that is out for it was written before the UNSUBSCRIBE that is
     * owed now; one that is not written never will be ([withdrawAsk]). So the server ends without it.
     */
    fun drop(key: String): DropClaim {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held === Held.Absent || held.stage is Stage.Leaving) return DropClaim.NotHeld
            if (held.routes.isNotEmpty()) return DropClaim.BeingRead
            // Its only reader left before the server ever answered: that SUBSCRIBE takes care of itself.
            if (held.stage is Stage.Asking && held.prior === Prior.None && held.reader === Reader.Came) return DropClaim.NotHeld
            val leaving = Stage.Leaving(CompletableDeferred())
            val next = Held(held.filter, held.options, held.id, held.qos, leaving, emptyArray(), Prior.None, held.granted)
            if (table.compareAndSet(now, now.swap(held, next))) return DropClaim.Won(held, leaving)
        }
    }

    /** [claim] could not be stored: the filter is held as before, and whoever waits may ask. */
    fun notDropped(claim: DropClaim.Won) {
        while (true) {
            val now = table.load()
            val held = now.find(claim.held.key)
            if (held.stage !== claim.leaving) break
            if (table.compareAndSet(now, now.swap(held, claim.held))) break
        }
        claim.leaving.done.complete(Unit)
    }

    /** The UNSUBSCRIBE for [leaving] is over (answered, or the session ended): the filter is gone, and whoever waits may ask again. */
    fun left(
        key: String,
        leaving: Stage.Leaving,
    ) {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== leaving) break
            if (table.compareAndSet(now, now.swap(held, Held.Absent))) break
        }
        leaving.done.complete(Unit)
    }

    /** The SUBSCRIBE of [asking] was granted. True when the filter was waiting on it. */
    fun grant(
        key: String,
        asking: Stage.Asking,
    ): Boolean = grant(key, asking) { it.qos }

    /** As [grant], with the SUBACK's [code]: the QoS the server granted. A code that is no QoS (3 to 0x7F) is read as what was asked for. */
    fun grant(
        key: String,
        asking: Stage.Asking,
        code: Int,
    ): Boolean = grant(key, asking) { QoS.entries.getOrNull(code) ?: it.qos }

    private inline fun grant(
        key: String,
        asking: Stage.Asking,
        granting: (Held) -> QoS,
    ): Boolean {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== asking) return false
            val granted = granting(held)
            if (table.compareAndSet(
                    now,
                    now.swap(held, held.granted(granted)),
                )
            ) {
                return true
            }
        }
    }

    /**
     * The SUBSCRIBE of [asking] failed: the filter is dropped, or, when the SUBSCRIBE only raised the QoS, is held at what
     * it was before, for the readers that had it (those that still read it).
     */
    fun refuse(
        key: String,
        asking: Stage.Asking,
    ): Refusal {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held.stage !== asking) return Refusal.Nothing
            val before = held.prior
            val ended: List<Route>
            val next: Held
            if (before is Prior.Was) {
                ended = held.routes.filter { r -> before.held.routes.none { it === r } }
                next =
                    before.held.with(
                        routes =
                            before.held.routes
                                .filter { r -> held.routes.any { it === r } }
                                .toTypedArray(),
                    )
            } else {
                ended = held.routes.asList()
                next = Held.Absent
            }
            if (table.compareAndSet(now, now.swap(held, next))) return Refusal.Dropped(ended, next)
        }
    }

    /**
     * The lane is about to write [asking]'s SUBSCRIBE and decides, in one compare-and-set on the table, whether anybody
     * still reads the filter: then it is written ([Withdrawal.StillRead]); else the SUBSCRIBE is dropped, and a reader that
     * comes after sees the table without it and asks afresh. A reader joining first is a reader: the decision and the join
     * are ordered by the table. What the filter becomes follows from what the broker can have [heard].
     */
    fun withdrawAsk(
        key: String,
        asking: Stage.Asking,
        heard: Heard,
    ): Withdrawal {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            // The application dropped the filter meanwhile. Its UNSUBSCRIBE may be on the wire already, and nothing may come after it.
            if (held.stage !== asking) return Withdrawal.Dropped
            if (held.routes.isNotEmpty()) return Withdrawal.StillRead
            // The server is to hold it for a reader who has not come; only a SUBSCRIBE that was never written is dropped.
            if (held.reader is Reader.Expected && (heard !== Heard.Never || held.prior === Prior.None)) return Withdrawal.StillRead
            val before = held.prior
            // What the broker held before this SUBSCRIBE: the filter as it was, or nothing.
            val earlier = if (before is Prior.Was) before.held.with(routes = emptyArray()) else Held.Absent
            val next: Held
            val result: Withdrawal
            when (heard) {
                Heard.NoSession -> {
                    next = Held.Absent
                    result = Withdrawal.Gone
                }
                Heard.Never ->
                    if (earlier === Held.Absent) {
                        next = Held.Absent
                        result = Withdrawal.Gone
                    } else {
                        next = earlier
                        result = Withdrawal.Restored(earlier)
                    }
                Heard.MayHold -> {
                    val leaving = Stage.Leaving(CompletableDeferred())
                    next = (if (earlier === Held.Absent) held.with(prior = Prior.None) else earlier).with(stage = leaving)
                    result = Withdrawal.Unwinding(held.filter, leaving)
                }
            }
            if (table.compareAndSet(now, now.swap(held, next))) return result
        }
    }

    /** [key]'s filter, now asking again as [asking]; [Held.Absent] when it is not granted with readers (any more). */
    fun reask(
        key: String,
        asking: Stage.Asking,
    ): Held {
        while (true) {
            val now = table.load()
            val held = now.find(key)
            if (held === Held.Absent || held.stage !== Stage.Granted || !held.isWanted) return Held.Absent
            val again = held.with(stage = asking)
            if (table.compareAndSet(now, now.swap(held, again))) return again
        }
    }

    internal companion object {
        /** §3.8.2.1.2: a Subscription Identifier is 1 to 268,435,455. */
        const val MAX_SUBSCRIPTION_ID = 268_435_455
    }
}
