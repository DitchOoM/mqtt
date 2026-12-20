package com.ditchoom.mqtt

import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CompletableDeferred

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
    val options: SubscriptionOptions,
    val id: Int,
    val qos: QoS,
    val stage: Stage,
    val routes: Array<Route>,
    val prior: Prior,
) {
    val key: String = filter.toString()

    fun with(
        stage: Stage = this.stage,
        routes: Array<Route> = this.routes,
        qos: QoS = this.qos,
        prior: Prior = this.prior,
    ): Held = Held(filter, options, id, qos, stage, routes, prior)

    fun plus(route: Route): Held = with(routes = routes + route)

    fun minus(route: Route): Held = with(routes = routes.filter { it !== route }.toTypedArray())

    override fun toString(): String = "Held($key, $qos, id $id, ${routes.size} readers)"

    companion object {
        /** What a lookup that finds nothing answers: no filter, no readers. */
        val Absent: Held =
            Held(
                TopicFilter.of("#"),
                SubscriptionOptions.of(QoS.AtMostOnce),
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
            return FilterTable(held.toTypedArray(), held.flatMap { it.routes.asList() }.toTypedArray(), slots)
        }
    }
}

/** Whose room an UNSUBSCRIBE the client sends on its own uses. */
internal sealed interface Place {
    /** The lane's own two (beside the callers' places): nobody waits and nothing is freed. */
    object Lane : Place

    /** A caller's place, kept for it; freed when the UNSUBSCRIBE is over. */
    object Caller : Place
}
