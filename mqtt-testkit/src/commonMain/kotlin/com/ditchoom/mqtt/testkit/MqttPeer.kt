@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.mqtt.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.mqtt.client.MqttProtocol
import com.ditchoom.mqtt.client.MqttSettings
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.LinkOpened
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Submitted
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.Scrubbed
import com.ditchoom.sansio.testkit.Verdict
import com.ditchoom.sansio.testkit.scrubbed
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.app.AppFileRefused
import com.ditchoom.testkit.app.AppPeer
import com.ditchoom.testkit.app.AppProblem
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.Capture
import com.ditchoom.testkit.app.FileProblem
import com.ditchoom.testkit.app.PeerScrub
import com.ditchoom.testkit.net.bindTcp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The settings the app's MQTT client takes in this run: the default in a replay, and the same keeping everything the client went through
 * in `recordApp`. The app's own code is the same in both.
 */
@OptIn(RecordsRealBytes::class)
public val AppRun.mqttSettings: MqttSettings get() = recording(MqttSettings.Default)

/** [settings], keeping what the client went through when this run records. */
@RecordsRealBytes
public fun AppRun.recording(settings: MqttSettings): MqttSettings =
    when (val kept = capture) {
        Capture.Off -> settings
        is Capture.Into -> settings.withReplay(kept.recorder)
    }

/**
 * The recorded broker of an app's MQTT client, for `recordApp` and `appReplayTest`: each connection the app makes is given the bytes the
 * recorded one got, each once the app has sent as much as the recorded client had, after the recorded time, and ends as that one did.
 *
 * It is a tape and not a broker: the packets name the identifiers of the recorded session, so the app must make the same calls in the
 * same order. A connection more than recorded, or bytes that never come, fail the test. A request of 5.0 carries a new Correlation Data
 * each run, which the recorded answer does not know: replay those at the session, with `replayTest` and [MqttProtocol].
 *
 * ```
 * @Test fun theLampTurnsOn() = appReplayTest(recordingFile("lamp.rec"), MqttPeer.of(connect)) { lamp() }
 * ```
 */
public class MqttPeer private constructor(
    private val protocol: MqttProtocol,
) : AppPeer {
    override fun plays(protocol: String): Boolean = protocol == this.protocol.name

    override fun claim(
        sessions: List<Where.Session>,
        dialed: List<String>,
    ): List<RecordedConnection> {
        val origin = if (dialed.size == 1) Origin.At(dialed[0]) else Origin.Unknown
        return sessions.filter { it.name.startsWith("session#") }.map { RecordedConnection(it, protocol.name, origin) }
    }

    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) {
        val byAddress = LinkedHashMap<String, MutableList<Link>>()
        for (i in 0 until file.connections.size) {
            val connection = file.connections[i]
            if (!plays(connection.protocol)) continue
            val address =
                when (val to = connection.origin) {
                    is Origin.At -> to.address
                    Origin.Unknown -> throw AppFileRefused(FileProblem.NoOrigin)
                }
            byAddress.getOrPut(address) { ArrayList() } += linksOf(file, connection.session)
        }
        for ((address, links) in byAddress) serve(run, address, links)
    }

    private fun serve(
        run: AppReplay,
        address: String,
        links: List<Link>,
    ) {
        val slots = links.indices.map { run.ledger.expect("mqtt $address connection ${it + 1}") }
        var taken = 0
        run.net.host(address.substringBeforeLast(':')) {
            launch {
                val _ =
                    run.net.bindTcp(BindTo.anyAddress(Port(address.substringAfterLast(':').toInt())), run.config) {
                        serve {
                            val number = taken++
                            if (number < links.size) {
                                slots[number].made()
                                play(this, links[number], run, "connection ${number + 1} to $address")
                            } else {
                                run.unknown("connection ${number + 1} to $address", "the recording holds ${links.size} connection(s)")
                            }
                        }
                    }
            }
        }
    }

    private suspend fun play(
        connection: TcpConnection,
        link: Link,
        run: AppReplay,
        name: String,
    ) {
        val sent = MutableStateFlow(0L)
        coroutineScope {
            val reading =
                launch {
                    val _ =
                        connection.readEach {
                            val count = remaining
                            skip()
                            sent.value += count
                        }
                }
            if (!answer(connection, link, sent, run, name)) reading.cancel()
        }
    }

    /** Gives the packets of [link] as the app sends what was sent for them; false when the app never did, which the test hears. */
    private suspend fun answer(
        connection: TcpConnection,
        link: Link,
        sent: MutableStateFlow<Long>,
        run: AppReplay,
        name: String,
    ): Boolean {
        var since = link.opened
        for (step in link.steps) {
            if (sent.value < step.after && withTimeoutOrNull(PATIENCE) { sent.first { it >= step.after } } == null) {
                run.unknown(
                    "${sent.value} bytes sent on $name",
                    "the recorded client had sent ${step.after} bytes before the broker's next packet",
                )
                return false
            }
            val gap = (step.at.raw - since.raw).coerceAtLeast(0).nanoseconds
            if (gap.isPositive()) delay(gap)
            since = step.at
            when (step) {
                is Step.Packets -> {
                    val _ = connection.write(step.bytes)
                }
                is Step.Over ->
                    if (step.end === End.PeerFinished) {
                        val _ = connection.closeWrite()
                    } else {
                        connection.close()
                    }
            }
        }
        return true
    }

    private fun AppReplay.unknown(
        asked: String,
        closest: String,
    ) = ledger.unknown(
        AppProblem.UnknownCall(asked, ledger.nextNumber(), currentTime.milliseconds, closest, emptyList(), ledger.notYetAsked()),
    )

    /**
     * Overwrites [secrets] with `x`s of the same length in the topics and payloads the recording holds, and records what the client then
     * writes. The user name, the password and authentication data need no naming: they are in no recording, so naming one is answered
     * [PeerScrub.CouldNotCheck].
     */
    override suspend fun scrub(
        file: ReadBack.Replayable,
        secrets: Secrets,
        memory: BufferFactory,
    ): PeerScrub =
        when (val done = scrubbed(file, protocol, secrets, memory = memory) { Verdict.Fails("as recorded") }) {
            is Scrubbed.Done ->
                PeerScrub.Done(
                    done.recording,
                    listOf("${done.overwritten.inWholeBytes} bytes of named secrets replaced; payloads are kept"),
                )
            is Scrubbed.CouldNotCheck -> PeerScrub.CouldNotCheck(done.places.map { "$it" })
            is Scrubbed.Changed, is Scrubbed.NotFailing -> PeerScrub.Unreadable("$done")
        }

    override fun describe(
        file: ReadBack.Replayable,
        memory: BufferFactory,
    ): List<String> {
        val lines = ArrayList<String>()
        for (i in 0 until file.connections.size) {
            val connection = file.connections[i]
            if (!plays(connection.protocol)) continue
            val links = linksOf(file, connection.session)
            lines += "${connection.protocol} to ${connection.origin}, ${links.size} link(s)"
            for (r in file.recorder.recording().all) {
                val f = r.fact
                if (f is Submitted &&
                    f.at == connection.session
                ) {
                    lines +=
                        "  ${f.call.kind.padEnd(12)}${(0 until f.call.partCount).sumOf { f.call.partSize(it) }} B"
                }
            }
        }
        return lines
    }

    override fun toString(): String = "MqttPeer(${protocol.name})"

    /** One link as the broker's side saw it: what it did, and after how many bytes of the client. */
    private class Link(
        val opened: Nanos,
    ) {
        val steps = ArrayList<Step>()
        var sent = 0L
    }

    private sealed interface Step {
        val after: Long
        val at: Nanos

        class Packets(
            override val after: Long,
            override val at: Nanos,
            val bytes: ReadBuffer,
        ) : Step

        class Over(
            override val after: Long,
            override val at: Nanos,
            val end: Failure,
        ) : Step
    }

    private fun linksOf(
        file: ReadBack.Replayable,
        session: Where.Session,
    ): List<Link> {
        val links = LinkedHashMap<Int, Link>()
        for (r in file.recorder.recording().all) {
            when (val f = r.fact) {
                is LinkOpened -> if (f.at == session) links[f.link.raw] = Link(r.at)
                is FlushEnded -> if (f.at == session) links.getValue(f.link.raw).sent += f.wrote
                is Arrived ->
                    if (f.at == session && f.size > 0) {
                        val bytes = BufferFactory.managed().allocate(f.size.bytes)
                        f.writeTo(bytes)
                        bytes.resetForRead()
                        links.getValue(f.link.raw).let { it.steps += Step.Packets(it.sent, r.at, bytes) }
                    }
                is LinkEnded -> if (f.at == session) links.getValue(f.link.raw).let { it.steps += Step.Over(it.sent, r.at, f.end) }
                else -> Unit
            }
        }
        return links.values.toList()
    }

    public companion object {
        /** How long, in virtual time, the peer waits for the app to send what the recorded client had sent. */
        private val PATIENCE = 60.seconds

        /** The broker of a 3.1.1 client that connects as [connect]. */
        public fun of(
            connect: Mqtt311Connect,
            settings: MqttSettings = MqttSettings.Default,
        ): MqttPeer = MqttPeer(MqttProtocol(connect, settings))

        /** The broker of a 5.0 client that connects as [connect]. */
        public fun of(
            connect: Mqtt5Connect,
            settings: MqttSettings = MqttSettings.Default,
        ): MqttPeer = MqttPeer(MqttProtocol(connect, settings))
    }
}
