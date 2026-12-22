@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.EncodedTopic
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.EntryWaiters
import com.ditchoom.mqtt.connection.Keeping
import com.ditchoom.mqtt.connection.Ledger
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.SubscriptionIds
import com.ditchoom.mqtt.connection.Unread
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreFill
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * Counts, for each subscription the session keeps, the received messages nobody has handled, and drops a subscription when the application
 * asks for it. The lane writes; any thread reads.
 */
internal class KeptBook(
    private val core: ClientCore<*, *>,
) {
    // ── counting (lane) ─────────────────────────────────────────────────────────────────────────────────────────────

    private val all = Tally(Counted.Stage.Over)

    /** Of those that wait, the ones no kept subscription is for. One a handler has is the handler's. */
    @Volatile private var unclaimed = Tally(Counted.Stage.Handed)

    /** Every filter the session keeps, by its text. Replaced as a whole. */
    @Volatile private var kept: Map<String, Kept> = emptyMap()

    // The table [kept] was made from. Lane only.
    private var counted: FilterTable = FilterTable.Empty

    // Whether something changed since the callback was called last, and the fill it was called with. Lane only.
    private enum class Since { Nothing, Changed }

    private var since = Since.Nothing
    private var lastFill: StoreFill = StoreFill.NoStore

    private inner class One(
        val packet: ByteSegments,
        override val at: StoredAt,
    ) : Counted {
        override val bytes = packet.size.inWholeBytes
        override var stage = Counted.Stage.Waits
        var owners: List<Kept> = emptyList()

        override fun handed() {
            stage = Counted.Stage.Handed
            if (owners.isEmpty()) unclaimed.remove(this)
        }

        override fun over() {
            val before = stage
            if (before == Counted.Stage.Over) return
            stage = Counted.Stage.Over
            if (before == Counted.Stage.Waits && owners.isEmpty()) unclaimed.remove(this)
            all.remove(this)
            for (k in owners) k.tally.remove(this)
            since = Since.Changed
        }
    }

    /** [packet], which came at [at], waits from now on. */
    fun waits(
        packet: ByteSegments,
        at: StoredAt,
    ): Unread {
        recount()
        val one = One(packet, at)
        one.owners = ownersOf(one, kept.values)
        all.add(one)
        for (k in one.owners) k.tally.add(one)
        if (one.owners.isEmpty()) unclaimed.add(one)
        since = Since.Changed
        return one
    }

    /** Counts anew when the session keeps other filters than before. */
    private fun recount() {
        val now = core.book.snapshot()
        if (now === counted) return
        counted = now
        since = Since.Changed
        val filters = now.held.filter(::isKept)
        val before = kept
        if (filters.size == before.size && filters.all { before[it.key]?.id == it.id }) return
        val next = filters.associate { it.key to Kept(it.filter, it.id) }
        val left = Tally(Counted.Stage.Handed)
        for (one in all.queue) {
            if (one !is One || one.stage == Counted.Stage.Over) continue
            one.owners =
                if (one.stage == Counted.Stage.Handed) one.owners.mapNotNull { next[it.key] } else ownersOf(one, next.values)
            for (k in one.owners) k.tally.add(one)
            if (one.stage == Counted.Stage.Waits && one.owners.isEmpty()) left.add(one)
        }
        kept = next
        unclaimed = left
    }

    /** One the store has: not the reply topic, not one the broker was only just asked for, and nothing that is being given up. */
    private fun isKept(held: Held): Boolean =
        when (held.stage) {
            is Stage.Leaving -> false
            Stage.Granted -> held.routes.none { it.lasts == ClientCore.Lasts.WithTheClient }
            is Stage.Asking -> held.prior is Prior.Was || held.reader is Reader.Expected
        }

    private val ids = CarriedIds(CarriedIds.MAX)

    /** Those of [filters] that [one] is for, as a message is routed: by the identifiers it names, or by its topic when it names none. */
    private fun ownersOf(
        one: One,
        filters: Collection<Kept>,
    ): List<Kept> {
        val packet = one.packet.onlyRun()
        val wire = core.wire
        wire.peek(packet, Int.MAX_VALUE)
        val view = wire.inbound(packet)
        ids.count = wire.subscriptionIds(packet, view, ids.values)
        val names = wire.subscriptionIds == SubscriptionIds.Supported && ids.count > 0
        val at = packet.position() + view.topicOffset
        return filters.filter { k -> (!names || ids.has(k.id)) && k.matcher.matchesValidated(packet, at, view.topicLength) }
    }

    private fun CarriedIds.has(id: Int): Boolean {
        for (i in 0 until count) if (values[i] == id) return true
        return false
    }

    /** What waits for no kept subscription. */
    private val leftOver: (Unread) -> Boolean = { it is One && it.owners.isEmpty() }

    /** What waits for no kept subscription and matches one of [filters]. */
    private fun leftBy(filters: List<EncodedTopic>): (Unread) -> Boolean =
        { unread ->
            unread is One && leftOver(unread) &&
                filters.any { filter ->
                    val packet = unread.packet.onlyRun()
                    core.wire.peek(packet, Int.MAX_VALUE)
                    val view = core.wire.inbound(packet)
                    filter.matchesValidated(packet, packet.position() + view.topicOffset, view.topicLength)
                }
        }

    /** Who holds most of what waits. Lane. */
    fun most(): MostUnread {
        val left = unclaimed
        val nobodys = left.read(::age)
        val most = kept.values.maxByOrNull { it.tally.bytes() }
        if (nobodys is UnreadMessages.Of && (most == null || nobodys.bytes > most.tally.bytes())) {
            return MostUnread.Unclaimed(core.machines.topicOf((left.queue.first() as One).packet), nobodys)
        }
        if (most == null) return MostUnread.Nobody
        return when (val unread = most.tally.read(::age)) {
            UnreadMessages.None -> MostUnread.Nobody
            is UnreadMessages.Of -> MostUnread.Filter(most.filter, unread)
        }
    }

    // ── what an earlier process left ────────────────────────────────────────────────────────────────────────────────

    /** Before the lane runs: counts it, and finishes the drops that process began. */
    fun opened() {
        val dropped =
            core.machines.stored.dropped
                .map { matcherOf(it.what.filter) }
        recount()
        core.machines.opened(leftBy(dropped))
    }

    /** The UNSUBSCRIBEs that process owes. */
    fun oweAgain() {
        for (d in core.machines.stored.dropped) {
            val held = core.book.snapshot().find(d.what.filter.toString())
            val leaving = held.stage as? Stage.Leaving ?: continue
            core.owed.owe(TakeBack(core, core.unsubscribeBody(held.filter), held.key, leaving))
        }
    }

    // ── dropping ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** What a caller wants deleted. Two that want the same ask for one thing. */
    private sealed interface Wanted {
        data class Subscription(
            val filter: TopicFilter,
        ) : Wanted

        data object Unclaimed : Wanted
    }

    /** What its caller hears. */
    private sealed interface Heard {
        class Deleted(
            val messages: Int,
            val bytes: Long,
            val link: Link,
        ) : Heard

        object Nothing : Heard

        object BeingRead : Heard

        class StoreStopped(
            val why: StoreFailure.AtWork,
        ) : Heard

        class ClientEnded(
            val why: Failure,
        ) : Heard
    }

    /** Whether one was up when it was stored. */
    private enum class Link { Up, Down }

    private class Ask(
        val what: Wanted,
    ) {
        val answer = CompletableDeferred<Heard>()
    }

    /** What the store was given and has not answered. */
    private class Asked(
        val what: Wanted,
        first: Ask,
        val how: DropClaim,
        val messages: Int,
        val bytes: Long,
    ) {
        private val asks = arrayListOf(first)

        /** [more] asked for the same: they hear what [first] hears. */
        fun join(more: Ask) {
            asks += more
        }

        /** Whoever waits for [other] waits for this from now on. */
        fun join(other: Asked) {
            asks += other.asks
        }

        fun tell(heard: Heard) {
            for (ask in asks) ask.answer.complete(heard)
        }
    }

    private val asks = AtomicReference<List<Ask>>(emptyList())

    // By the entry whose note the store reports. Lane only.
    private val waiting = EntryWaiters<Asked>()

    suspend fun drop(filter: TopicFilter): DropResult =
        when (val heard = ask(Wanted.Subscription(filter))) {
            is Heard.Deleted ->
                when (heard.link) {
                    Link.Up -> DropResult.Dropped(heard.messages, heard.bytes)
                    Link.Down -> DropResult.DroppedOffline(heard.messages, heard.bytes)
                }
            Heard.Nothing -> DropResult.NotKept
            Heard.BeingRead -> DropResult.BeingRead
            is Heard.StoreStopped -> DropResult.StoreStopped(heard.why)
            is Heard.ClientEnded -> DropResult.ClientEnded(heard.why)
        }

    suspend fun deleteUnclaimed(): UnclaimedResult =
        when (val heard = ask(Wanted.Unclaimed)) {
            is Heard.Deleted -> UnclaimedResult.Deleted(heard.messages, heard.bytes)
            // Nobody can be reading what no subscription is for.
            Heard.Nothing, Heard.BeingRead -> UnclaimedResult.NoneWaited
            is Heard.StoreStopped -> DropResult.StoreStopped(heard.why)
            is Heard.ClientEnded -> DropResult.ClientEnded(heard.why)
        }

    private suspend fun ask(what: Wanted): Heard {
        if (!core.machines.keepsMessages) return Heard.Nothing
        val ask = Ask(what)
        while (true) {
            val now = asks.load()
            if (asks.compareAndSet(now, now + ask)) break
        }
        core.session.laneWake.wake()
        // Asked as the lane ended: either its end finds this ask, or this finds that it ended.
        when (val now = end) {
            End.NotYet -> Unit
            is End.Of -> endAsks(now.why)
        }
        return ask.answer.await()
    }

    private sealed interface End {
        object NotYet : End

        class Of(
            val why: Failure,
        ) : End
    }

    @Volatile private var end: End = End.NotYet

    private fun endAsks(why: Failure) {
        for (ask in asks.exchange(emptyList())) ask.answer.complete(Heard.ClientEnded(why))
    }

    /** The lane is over. */
    fun over(why: Failure) {
        end = End.Of(why)
        endAsks(why)
        waiting.takeAll { it.tell(Heard.ClientEnded(why)) }
    }

    /** Lane, at the end of each pass, link or no link, and before what the pass has for the store is committed. */
    fun pass() {
        val keeping = core.machines.keeping
        if (keeping !is Keeping.InStore) return
        recount()
        if (asks.load().isEmpty()) return
        val now = asks.exchange(emptyList())
        for ((at, ask) in now.withIndex()) {
            if (!keeping.ledger.isStopped && !keeping.ledger.hasRoom) {
                // The store owes more answers than can be followed: the next of them wakes the lane.
                again(now.subList(at, now.size))
                return
            }
            delete(keeping.ledger, ask)
        }
    }

    private fun again(rest: List<Ask>) {
        while (true) {
            val now = asks.load()
            if (asks.compareAndSet(now, rest + now)) return
        }
    }

    private fun delete(
        ledger: Ledger,
        ask: Ask,
    ) {
        if (ledger.isStopped) {
            ask.answer.complete(stopped(ledger))
            return
        }
        if (ledger.isForgotten) {
            ask.answer.complete(Heard.ClientEnded(SessionEnded))
            return
        }
        waiting.forEach { _, asked -> if (asked.what == ask.what) return asked.join(ask) }
        when (val what = ask.what) {
            is Wanted.Subscription -> {
                val key = what.filter.toString()
                val how = core.book.drop(key)
                if (how === DropClaim.BeingRead) {
                    ask.answer.complete(Heard.BeingRead)
                    return
                }
                recount()
                begun(ledger, ask, how, ledger.drop(key, leftBy(listOf(matcherOf(what.filter)))))
            }
            Wanted.Unclaimed -> begun(ledger, ask, DropClaim.NotHeld, ledger.delete(leftOver))
        }
    }

    private fun begun(
        ledger: Ledger,
        ask: Ask,
        how: DropClaim,
        dropping: Ledger.Dropping,
    ) {
        val asked = Asked(ask.what, ask, how, dropping.messages, dropping.bytes)
        when (val until = dropping.until) {
            is Ledger.Until.Stored -> {
                waiting.add(until.entry, asked) { it.join(asked) }
                if (ledger.isStopped) lost(until.entry)
            }
            Ledger.Until.Now -> if (dropping.messages == 0 && how === DropClaim.NotHeld) asked.tell(Heard.Nothing) else deleted(asked)
        }
    }

    private fun stopped(ledger: Ledger) = Heard.StoreStopped(ledger.whyStopped().why)

    /** The store has it: only now the server is told, so that no run believes in a subscription the server does not hold. */
    fun stored(entry: Long) = waiting.take(entry, { }, ::deleted)

    private fun deleted(asked: Asked) {
        val how = asked.how
        if (how is DropClaim.Won) {
            core.owed.owe(TakeBack(core, core.unsubscribeBody(how.held.filter), how.held.key, how.leaving))
        }
        asked.tell(Heard.Deleted(asked.messages, asked.bytes, if (core.machines.online()) Link.Up else Link.Down))
    }

    /** The store stopped before it had it. */
    fun lost(entry: Long) =
        waiting.take(entry, { }) { asked ->
            val how = asked.how
            if (how is DropClaim.Won) core.book.notDropped(how)
            val keeping = core.machines.keeping
            if (keeping is Keeping.InStore) asked.tell(stopped(keeping.ledger))
        }

    // ── reading (any thread) ────────────────────────────────────────────────────────────────────────────────────────

    private fun age(at: StoredAt): Duration {
        val keeping = core.machines.keeping
        return if (keeping is Keeping.InStore) keeping.ledger.ageOf(at) else Duration.ZERO
    }

    fun subscriptions(): List<KeptSubscription> {
        if (!core.machines.keepsMessages) return emptyList()
        val counts = kept
        return core.book
            .snapshot()
            .held
            .filter(::isKept)
            .map { held ->
                val unread = counts[held.key]?.tally?.read(::age) ?: UnreadMessages.None
                KeptSubscription(held.filter, if (held.routes.isEmpty()) ReadBy.Nobody else ReadBy.ThisRun, unread)
            }
    }

    fun unread(): UnreadMessages = all.read(::age)

    fun unclaimed(): UnreadMessages = unclaimed.read(::age)

    fun fill(): StoreFill {
        val keeping = core.machines.keeping
        return if (keeping is Keeping.InStore) keeping.ledger.fillNow else StoreFill.NoStore
    }

    // ── the callback ────────────────────────────────────────────────────────────────────────────────────────────────

    private sealed interface Callback {
        val shown: KeptCallback

        object None : Callback {
            override val shown: KeptCallback get() = KeptCallback.NotSet
        }

        class Set(
            val session: KeptSession,
            val change: KeptChange,
        ) : Callback {
            override val shown: KeptCallback get() = KeptCallback.Active
        }

        class Threw(
            error: Throwable,
        ) : Callback {
            override val shown: KeptCallback = KeptCallback.Threw(error)
        }
    }

    private val callback = AtomicReference<Callback>(Callback.None)

    fun callbackNow(): KeptCallback = callback.load().shown

    fun onChange(
        session: KeptSession,
        change: KeptChange,
    ) = callback.store(Callback.Set(session, change))

    /** Lane: the pass is committed. */
    fun committed() {
        val keeping = core.machines.keeping
        if (keeping is Keeping.InStore && keeping.ledger.fill !== lastFill) {
            val before = lastFill
            val fill = keeping.ledger.fill
            lastFill = fill
            if (before !is StoreFill.Of || before.entries != fill.entries || before.bytes != fill.bytes) since = Since.Changed
        }
        if (since == Since.Nothing) return
        since = Since.Nothing
        val now = callback.load()
        if (now !is Callback.Set) return
        try {
            now.change.changed(now.session)
        } catch (thrown: Throwable) {
            // One set meanwhile, by the callback itself or another thread, stays.
            val _ = callback.compareAndSet(now, Callback.Threw(thrown))
        }
    }
}

private fun matcherOf(filter: TopicFilter): EncodedTopic = context(BufferFactory.managed()) { EncodedTopic.encode(filter.withoutShare()) }

/** A kept filter with its Subscription Identifier, and what waits for it. */
private class Kept(
    val filter: TopicFilter,
    val id: Int,
) {
    val key: String = filter.toString()
    val matcher: EncodedTopic = matcherOf(filter)
    val tally = Tally(Counted.Stage.Over)
}

/** One message as a [Tally] counts it. Lane only. */
private interface Counted : Unread {
    enum class Stage { Waits, Handed, Over }

    val at: StoredAt
    val bytes: Long
    val stage: Stage
}

/** Unread messages, each until its stage is [leaves] or a later one: the lane counts, any thread reads. */
private class Tally(
    private val leaves: Counted.Stage,
) {
    private val messages = AtomicInt(0)
    private val bytes = AtomicLong(0)
    private val oldest = AtomicLong(0)

    /** Lane: in the order they came. One that is not counted any more leaves when nothing older is in front of it: the first one counts. */
    val queue = ArrayDeque<Counted>()

    fun add(one: Counted) {
        queue.addLast(one)
        if (queue.size == 1) oldest.store(one.at.epochMillis)
        bytes.store(bytes.load() + one.bytes)
        messages.store(messages.load() + 1)
    }

    /** [one], which was counted, has come to [leaves]. */
    fun remove(one: Counted) {
        messages.store(messages.load() - 1)
        bytes.store(bytes.load() - one.bytes)
        while (queue.isNotEmpty() && queue.first().stage >= leaves) queue.removeFirst()
        if (queue.isNotEmpty()) oldest.store(queue.first().at.epochMillis)
    }

    fun bytes(): Long = bytes.load()

    inline fun read(age: (StoredAt) -> Duration): UnreadMessages {
        val now = messages.load()
        return if (now <= 0) UnreadMessages.None else UnreadMessages.Of(now, bytes.load(), age(StoredAt(oldest.load())))
    }
}
