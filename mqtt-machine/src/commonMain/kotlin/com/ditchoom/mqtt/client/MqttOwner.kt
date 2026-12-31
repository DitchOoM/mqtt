@file:OptIn(EngineApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

// An MQTT client is opened on an owner (`ConnectionScope`), as TCP and QUIC are: `connectMqtt` (3.1.1) and `connectMqtt5` (5.0), each
// in two forms. The plain form answers the client at once (CONNECT happens in the background; see `Mqtt.state`), and the client
// ends with the owner. The block form runs a block on the client and ends it with the block. There is no form without an owner and
// no `run()` to launch: nothing is left running that no owner knows of.

/**
 * Opens an MQTT 3.1.1 session over [transport] on this owner and answers the client at once; it dials, pumps and reconnects by
 * [settings] in the background (the pump runs on [pump], never on the caller's thread) until the owner ends it, [Mqtt.close] is
 * called, or the reconnect plan gives up. The client leaves the owner when it ends on its own. Or answers why there is none:
 * [com.ditchoom.transport.ScopeEnded] when this owner began to end, so nothing was dialled. [onThrow] is what a throw out of the
 * block form's block does, unless the open says otherwise.
 *
 * [store] is where the session is kept beyond this client ([MqttStore.None]: nowhere). With one, this suspends until the store is open
 * and what it held is read, and answers [MqttStoreRefused] when that is refused.
 *
 * Ending: a graceful end sends DISCONNECT (3.1.1 and 5.0 §3.14) and waits for the link to close, within the end's limit and the
 * settings' `closeWithin`; an immediate end cuts the link, so a publish not yet acknowledged is cut with it and is told in the
 * report as [MqttUnfinished].
 *
 * ```
 * connectionScope {
 *     val mqtt = connectMqtt(transport, Mqtt311Connect("sensor-7")).orReturn { return it }
 *     mqtt.publish(topic, reading, QoS.AtLeastOnce)
 * }
 * ```
 */
public suspend fun ConnectionScope.connectMqtt(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings = MqttSettings.Default,
    onThrow: OnThrow = this.onThrow,
    pump: CoroutineDispatcher = Dispatchers.Default,
    store: MqttStore = MqttStore.None,
): Outcome<Mqtt, Failure> =
    openStored(store, connect.clientId, connect.asks(), ProtocolVersion.V311, transport, settings, onThrow, pump) { records ->
        Mqtt(transport, connect, settings, records = records)
    }.fold({ Outcome.ok(it.mqtt) }, { Outcome.failed(it) })

/** As [connectMqtt] for an MQTT 5.0 session, answering an [Mqtt5]. */
public suspend fun ConnectionScope.connectMqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings = MqttSettings.Default,
    onThrow: OnThrow = this.onThrow,
    pump: CoroutineDispatcher = Dispatchers.Default,
    store: MqttStore = MqttStore.None,
): Outcome<Mqtt5, Failure> =
    openStored(store, connect.clientId, connect.asks(), ProtocolVersion.V5, transport, settings, onThrow, pump) { records ->
        Mqtt5(transport, connect, settings, records = records)
    }.fold({ Outcome.ok(it.mqtt) }, { Outcome.failed(it) })

/**
 * [connectMqtt] on this owner, then [block] with the client as its receiver. When [block] ends the client ends: gracefully after
 * a return (this waits for it, within the settings' `closeWithin`), gracefully in the background after a cancellation (the
 * caller leaves at once), and as [onThrow] says after a throw (which goes on to the caller): cut for [OnThrow.Cut], a graceful end
 * in the background for [OnThrow.Finish]. The failure is only the open's; [block] did not run then.
 */
public suspend fun <R> ConnectionScope.connectMqtt(
    transport: Transport,
    connect: Mqtt311Connect,
    settings: MqttSettings = MqttSettings.Default,
    onThrow: OnThrow = this.onThrow,
    pump: CoroutineDispatcher = Dispatchers.Default,
    store: MqttStore = MqttStore.None,
    block: suspend Mqtt.() -> R,
): Outcome<R, Failure> =
    openStored(store, connect.clientId, connect.asks(), ProtocolVersion.V311, transport, settings, onThrow, pump) { records ->
        Mqtt(transport, connect, settings, records = records)
    }.ran(block)

/** As the block form of [connectMqtt] for an MQTT 5.0 session. */
public suspend fun <R> ConnectionScope.connectMqtt5(
    transport: Transport,
    connect: Mqtt5Connect,
    settings: MqttSettings = MqttSettings.Default,
    onThrow: OnThrow = this.onThrow,
    pump: CoroutineDispatcher = Dispatchers.Default,
    store: MqttStore = MqttStore.None,
    block: suspend Mqtt5.() -> R,
): Outcome<R, Failure> =
    openStored(store, connect.clientId, connect.asks(), ProtocolVersion.V5, transport, settings, onThrow, pump) { records ->
        Mqtt5(transport, connect, settings, records = records)
    }.ran(block)

private fun Mqtt311Connect.asks(): AsksToKeep =
    if (sessionPolicy ===
        SessionPolicy.AlwaysClean
    ) {
        AsksToKeep.Nothing
    } else {
        AsksToKeep.TheSession
    }

private fun Mqtt5Connect.asks(): AsksToKeep =
    if (sessionPolicy === SessionPolicy.AlwaysClean ||
        properties.sessionExpiry == Interval.seconds(0)
    ) {
        AsksToKeep.Nothing
    } else {
        AsksToKeep.TheSession
    }

/**
 * What an MQTT client left when its owner's end cut it: [unsettled] operations (publishes not yet at their milestone,
 * SUBSCRIBEs and UNSUBSCRIBEs not yet answered) the session never finished. A graceful end that finished leaves none.
 */
public class MqttUnfinished internal constructor(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    public val unsettled: Int,
) : Unfinished {
    override fun describe(out: FactWriter) = out.put("unsettled", unsettled.toLong())

    override fun toString(): String = "MqttUnfinished($at, $why, unsettled=$unsettled)"
}

/** Takes [mqtt] onto this owner and starts its pump: what both `connectMqtt` forms do; tests use it for a client they built themselves. */
internal suspend fun <M : Mqtt> ConnectionScope.open(
    mqtt: M,
    onThrow: OnThrow,
    pump: CoroutineDispatcher,
    store: OpenStore = OpenStore.None,
): Outcome<OwnedMqtt<M>, Failure> {
    refusal()?.let { return Outcome.failed(it) }
    val owned = OwnedMqtt(mqtt, LinkNames.next("mqtt"), onThrow, store)
    val place = admit(owned) ?: return Outcome.failed(refuse(owned))
    owned.start(this, place, pump)
    return Outcome.ok(owned)
}

/** Runs [block] on the client [this] answered, and ends the client as the doc of the block form says. */
private suspend fun <M : Mqtt, R> Outcome<OwnedMqtt<M>, Failure>.ran(block: suspend M.() -> R): Outcome<R, Failure> =
    fold(
        ok = { owned ->
            var thrown: Throwable? = null
            var returned = false
            try {
                val result = owned.mqtt.block()
                returned = true
                Outcome.ok(result)
            } catch (t: Throwable) {
                if (t !is CancellationException) thrown = t
                throw t
            } finally {
                when {
                    // The caller leaves at once; the goodbye goes on in the background, bounded by the settings' limit.
                    returned ->
                        withContext(
                            NonCancellable,
                        ) { owned.endGracefully(ScopeEnd.BlockReturned, owned.mqtt.core.settings.closeWithin) }
                    thrown != null -> owned.endAfterThrowNow()
                    else -> owned.askClose()
                }
            }
        },
        no = { Outcome.failed(it) },
    )

/**
 * An MQTT client as its owner holds it: the pump, and the three ends. Every end may come twice or at once (the owner's end and
 * a [Mqtt.close], a block's end): the first graceful end asks the session to close, later ones wait for the same end.
 */
internal class OwnedMqtt<M : Mqtt>(
    val mqtt: M,
    override val at: Where.Link,
    override val onThrow: OnThrow,
    private val store: OpenStore = OpenStore.None,
) : Owned {
    private val core: ClientCore<*, *> get() = mqtt.core

    /** How the session ended: its last failure, once it has. */
    val over = CompletableDeferred<SessionClosed>()
    private val placed = AtomicReference<Held?>(null)
    private val pumping = AtomicReference<Job?>(null)

    private class Held(
        val owner: ConnectionScope,
        val place: Placed,
    )

    /** Starts the pump on [pump]: dial, run, reconnect, until the session is over. */
    fun start(
        owner: ConnectionScope,
        place: Placed,
        pump: CoroutineDispatcher,
    ) {
        placed.store(Held(owner, place))
        val job =
            CoroutineScope(SupervisorJob() + pump + CoroutineName(at.name)).launch(start = CoroutineStart.UNDISPATCHED) {
                // Whoever waits for the client to be over may open its store at once: so that is let go of first.
                try {
                    val closed =
                        try {
                            mqtt.run()
                        } finally {
                            store.close()
                        }
                    over.complete(closed)
                } catch (e: CancellationException) {
                    over.complete(SessionClosed(End.WeFinished))
                    throw e
                } catch (t: Throwable) {
                    // A bug on the lane: the waiters already got End.Threw. It is never swallowed: it goes on to the pump's handler.
                    over.complete(SessionClosed(End.Threw(t)))
                    throw t
                } finally {
                    placed.load()?.let { it.owner.leave(it.place) }
                }
            }
        pumping.store(job)
        core.dialPendingClose = { pumping.load()?.cancel() }
    }

    /** Asks the session to close in order, without waiting: what a block's cancellation and [Mqtt.close] do. */
    fun askClose() = core.close()

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        val owing = core.unsettled()
        core.close(minOf(within, core.settings.closeWithin))
        return account(owing, over.await())
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        val owing = core.unsettled()
        // One goodbye is asked for, then the link is cut at once: nothing waits.
        core.close(Duration.ZERO)
        pumping.load()?.cancelAndJoin()
        return account(owing, over.await(), why)
    }

    /** The block threw: as [onThrow] says. Never suspends: a cut is a cancellation, a finish a background close. */
    fun endAfterThrowNow() {
        when (onThrow) {
            OnThrow.Cut -> pumping.load()?.cancel()
            OnThrow.Finish -> core.close()
        }
    }

    /** What [owing] operations were still open when this end began, in the words of how the session ended. */
    private fun account(
        owing: Int,
        closed: SessionClosed,
        asked: UnfinishedWhy? = null,
    ): OwnedEnd {
        if (owing == 0) return OwnedEnd.Clean
        val why = asked ?: if (closed.last == End.WeFinished) null else UnfinishedWhy.PeerGone(closed.last.asEnd())
        return if (why == null) OwnedEnd.Clean else OwnedEnd.of(MqttUnfinished(at, why, owing))
    }
}
