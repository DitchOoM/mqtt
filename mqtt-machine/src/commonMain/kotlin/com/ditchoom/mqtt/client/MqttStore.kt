@file:OptIn(MqttEngineApi::class, EngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.MqttDecodeException
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.StoreBrokeItsContract
import com.ditchoom.mqtt.connection.StoredNoPublish
import com.ditchoom.mqtt.connection.StoredOverLimit
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.store.Discarding
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreBounds
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreLimit
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreTail
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.WarnAt
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * Where a client keeps its session: what [connectMqtt] and [connectMqtt5] are given as `store`.
 *
 * **[None]**, the default: nothing outlives the client. A message is held, and acknowledged once its handler is done: the broker answers
 * for it until then. One no subscription matches is dealt with as [MqttSettings.unmatched] says. [Mqtt.close] ends the session at the broker.
 *
 * **A store** keeps the session: the QoS 1 and 2 publishes that are not finished, the subscriptions, and the received messages nobody
 * could handle yet. The next client with the same store, broker and client id goes on where this one stopped, however it ended.
 * - `close()` means "away": the broker keeps the session and queues for it. No further message is handed to a handler, the next run gets
 *   those that waited; a handler that began has half of `closeWithin` ([MqttSettings]) before DISCONNECT leaves, and all of it before the
 *   client is over.
 * - **A QoS 2 message is handled once, across runs, with one exception:** the process ends, or the client is cut or its close's limit
 *   passes, after a handler began and before "handled" is stored. Then the next run handles the message again, because nobody knows how far
 *   the handler came. What must not happen twice belongs into one transaction with a key of the message, on the application's side.
 * - A publish is stored before it is sent. [PublishResult.Failed] still means that it never leaves; [PublishResult.QueuedInStore] is the
 *   answer when a later run may send it. Only a client given a store can answer it: the type of the client says so.
 * - A received message whose handler is ready goes straight to it and is acknowledged when the handler is done, as without a store:
 *   it is not written (at QoS 2 its packet identifier is, for as long as the broker may repeat it). One that cannot be handled now is
 *   stored and then acknowledged: with a store, acknowledged means "this side has it safely and answers for it".
 * - The application has not subscribed yet: the message waits, in order, until it does, in this run or a later one, and holds up no other
 *   topic. The observer hears of it ([MqttMessagesUnread]), and it counts against the store's limit. A subscription that no run reads any more
 *   fills the store in the end, and then every topic stops: [Mqtt.kept] shows it, [MqttStoreNearlyFull] warns, [KeptSession.drop] ends it. A full
 *   store refuses messages and no subscription, so subscribing and reading always empties it.
 * - Its handler is behind: once more than three quarters of the window are unacknowledged, the oldest unhandled messages are stored, so
 *   that one slow handler does not stop every topic (acknowledgements must leave in order). The window is `maxHeldMessages` of
 *   [MqttSettings.limits], on 5.0 at most the Receive Maximum of CONNECT. A small window is reached soon, and then messages are written
 *   that a larger one would not write; a window of 1 or 2 is never relieved, so there a slow handler does stop every topic.
 * - Questions ([Mqtt5.request]) are not kept: whoever waits for the response ends with the process.
 * - A 5.0 client accepts no Topic Aliases, whatever CONNECT announces.
 *
 * One client at a time: a second one is refused ([StoreFailure.InUse]). A store that cannot be opened is a refusal, never a silent start
 * without one: the application sees [MqttStoreRefused] and decides. To go on without the session, connect again without a store, knowing
 * that a 5.0 broker then forgets it.
 */
public sealed class MqttStore<out R : PublishResult> {
    /** How a client opened with this store answers a publish: [R]. */
    internal abstract val shape: ResultShape<R>

    /** Nothing outlives the client. A client given it answers [PublishResult.Settled], which has no case for the store. */
    public object None : MqttStore<PublishResult.Settled>() {
        override val shape: ResultShape<PublishResult.Settled> get() = ResultShape.Unstored

        override fun toString(): String = "MqttStore.None"
    }

    /** The session of one client id at [broker], in the store [engine] opens. What the modules that bring an engine make. */
    public class Kept
        @MqttEngineApi
        constructor(
            /** The broker as the application names it: with the client id, it names the session. */
            public val broker: BrokerEndpoint,
            internal val engine: MqttStoreEngineFactory,
            /** How full it may get before the observer hears of it ([MqttStoreNearlyFull]). */
            public val warnAt: WarnAt = WarnAt.ThreeQuarters,
            /** The calendar that says when an entry was stored. A later run compares with it, so it is the system's; a test gives its own. */
            internal val calendar: Clock = systemCalendar,
        ) : MqttStore<PublishResult>() {
            override val shape: ResultShape<PublishResult> get() = ResultShape.Stored

            /**
             * Destroys the session [clientId] has in this store, without reading it: its unsent publishes, its unread messages, its subscriptions.
             * For good, and only because the application says so: the client never does it on its own. It is the way out when a client was
             * refused ([MqttStoreRefused]) because the session is damaged, was written by a newer version of the library or as another MQTT
             * version, or needs more than the limits allow, and the application would rather begin anew than not at all.
             *
             * The broker still has its half. The next client with this store and client id begins a new session, and the broker's old one ends
             * then, whatever the [com.ditchoom.mqtt.SessionPolicy] is. To leave for good while a client is open, use [Mqtt.endSession].
             */
            public suspend fun discardSession(clientId: ClientId): DiscardResult =
                when (val discarding = engine.discard(SessionKey(broker, clientId))) {
                    Discarding.Done -> DiscardResult.Discarded
                    is Discarding.Refused ->
                        if (discarding.why == StoreFailure.InUse) DiscardResult.InUse else DiscardResult.StorageFailed(discarding.why)
                }

            override fun toString(): String = "MqttStore.Kept(${broker.value})"
        }

    public companion object {
        /**
         * A store in memory: it outlives the client, not the process. Hold it as long as the session is to live, and give it to one client
         * after the other. [bounds] limit what it holds (64 MiB of messages by default), and [warnAt] is how much of them it may hold before
         * the observer is warned. [calendar] says when a message was stored, which its expiry interval counts from: the system's, unless a
         * test gives its own.
         */
        @OptIn(MqttEngineApi::class)
        public fun inMemory(
            broker: BrokerEndpoint,
            bounds: StoreBounds = StoreBounds.Default,
            warnAt: WarnAt = WarnAt.ThreeQuarters,
            memory: BufferFactory = BufferFactory.managed(),
            calendar: Clock = systemCalendar,
        ): Kept = Kept(broker, InMemoryStore(memory, bounds), warnAt, calendar)
    }
}

/** The calendar of a store that was given none: the one place of this library that names the system's. */
@Suppress("SystemClockInProd")
private val systemCalendar: Clock get() = Clock.System

/** How [MqttStore.Kept.discardSession] ended. */
public sealed interface DiscardResult {
    /** The store holds nothing of the session, whether it held anything before or not. */
    public object Discarded : DiscardResult {
        override fun toString(): String = "DiscardResult.Discarded"
    }

    /** A client has the store open. Nothing was changed: close it first, or end its session with [Mqtt.endSession]. */
    public object InUse : DiscardResult {
        override fun toString(): String = "DiscardResult.InUse"
    }

    /** The storage did not do it, for [why]: the session, or a part of it, may still be there. */
    public class StorageFailed internal constructor(
        public val why: StoreFailure.AtOpen,
    ) : DiscardResult {
        override fun toString(): String = "DiscardResult.StorageFailed($why)"
    }
}

/**
 * The client was not opened, because its store was not: [why]. Nothing was dialled, and nothing in the store was changed. There is no
 * fallback to a client without a store: that would lose the session unseen.
 * [MqttStore.Kept.discardSession] gives the session up, when the application decides that.
 */
public class MqttStoreRefused(
    public val why: StoreFailure.Refusal,
) : MqttNotOpened {
    override val kind: FailureKind get() = why.failureKind()

    override fun toString(): String = "Failure/Mqtt/MqttStoreRefused(why=$why)"
}

/** The store has no room for the message, for [limit]. It was not sent. */
public class StoreIsFull(
    public val limit: StoreLimit,
) : MqttFailure {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Mqtt/StoreIsFull(limit=$limit)"
}

/** The store stopped, for good, because of [why]: what it cannot keep is not sent. Open the client anew. */
public class StoreIsStopped(
    public val why: StoreFailure.AtWork,
) : MqttFailure {
    override val kind: FailureKind get() = why.failureKind()

    override fun toString(): String = "Failure/Mqtt/StoreIsStopped(why=$why)"
}

/** The store a client has open. */
internal fun interface OpenStore {
    /** Lets go of it: when this returns, the next client can open it. After the client's lane is over. */
    suspend fun close()

    companion object {
        val None = OpenStore { }

        fun of(engine: MqttStoreEngine) = OpenStore { withContext(NonCancellable) { engine.close() } }
    }
}

/** The settler an engine is opened with, before there are [records] to settle in. */
private class Settler : PlaceSettler {
    @Volatile lateinit var records: Records.In

    override fun settle(
        place: Place,
        how: Settlement,
    ): Settle = records.settle(place, how)
}

/** What CONNECT asks the server to do with the session once its connection is over. */
internal enum class AsksToKeep { TheSession, Nothing }

/** Opens [store] for the client [clientId] and makes it with what the store held, or says why not. */
internal suspend fun <M : Mqtt<*>> ConnectionScope.openStored(
    store: MqttStore<*>,
    clientId: String,
    asks: AsksToKeep,
    version: ProtocolVersion,
    transport: Transport,
    settings: MqttSettings,
    onThrow: OnThrow,
    pump: CoroutineDispatcher,
    make: (Records) -> M,
): Outcome<OwnedMqtt<M>, MqttNotOpened> {
    if (store !is MqttStore.Kept) return open(make(Records.None), onThrow, pump)
    refusal()?.let { return Outcome.failed(OwnerEnded(it)) }
    if (clientId.isEmpty()) return refused(StoreFailure.NoClientId)
    if (asks == AsksToKeep.Nothing) return refused(StoreFailure.SessionNotKept)
    val settler = Settler()
    val opened =
        when (val opening = store.engine.open(settler)) {
            is StoreOpening.Refused -> return refused(opening.why)
            is StoreOpening.Opened -> opening
        }
    var kept = false
    var letGo: () -> Unit = {}
    try {
        val key = SessionKey(store.broker, ClientId(clientId))
        val session =
            when (val read = StoredSession.read(opened.engine, key, transport.memory)) {
                is StoredSession.Reading.Failed -> return refused(refusal(read.why))
                is StoredSession.Reading.Read -> read.session
            }
        letGo = session::free
        val beginning = session.beginning
        if (beginning is StoredSession.Beginning.Accepted && beginning.version != version) {
            return refused(StoreFailure.OtherVersion(beginning.version, version))
        }
        val watch = Watch.of(settings.peer.observer, ObserverDrains)
        val records =
            Records.In(opened.engine, key, {
                StoredAt(store.calendar.now().toEpochMilliseconds())
            }, watch, SessionNumbers.next(), session, store.warnAt, transport.watch())
        settler.records = records
        letGo = records::letGo
        val tail = opened.tail
        if (tail is StoreTail.CutOff) records.tell { MqttStoreRepaired(tail.bytes, records.at) }
        val mqtt =
            try {
                make(records)
            } catch (over: StoredOverLimit) {
                return refused(StoreFailure.OverLimits(over.needed, over.allowed))
            } catch (bad: StoredNoPublish) {
                return refused(StoreFailure.Damaged("a stored message: ${bad.message}"))
            } catch (bad: MqttDecodeException) {
                return refused(StoreFailure.Damaged("a stored message: ${bad.failure}"))
            }
        val owned = open(mqtt, onThrow, pump, OpenStore.of(opened.engine))
        kept = owned.fold({ true }, { false })
        return owned
    } finally {
        if (!kept) {
            // Whatever stood in the way, a throw out of [make] among it: no client has what was read.
            letGo()
            withContext(NonCancellable) { opened.engine.close() }
        }
    }
}

private fun refused(why: StoreFailure.Refusal): Outcome<Nothing, MqttNotOpened> = Outcome.failed(MqttStoreRefused(why))

private fun refusal(why: StoreFailure): StoreFailure.Refusal =
    when (why) {
        is StoreFailure.Refusal -> why
        StoreFailure.Closed -> StoreFailure.StorageFailed(StoreBrokeItsContract("it was closed while it was opened"))
    }
