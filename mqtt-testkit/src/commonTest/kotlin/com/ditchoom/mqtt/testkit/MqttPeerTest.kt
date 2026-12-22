@file:OptIn(RecordsRealBytes::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.MqttProtocol
import com.ditchoom.mqtt.client.MqttSubscription
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Credentials
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.app.AppFiles
import com.ditchoom.testkit.app.AppRecorded
import com.ditchoom.testkit.app.AppReplayFailed
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An app with an MQTT client is recorded against a broker once, and from then on tested against the file. */
class MqttPeerTest {
    private val connect =
        Mqtt5Connect("lamp-1")
            .withKeepAlive(KeepAlive.seconds(0))
            .withCredentials(Mqtt5Credentials.UsernameAndPassword("ada", "correct horse".toReadBuffer()))

    /** The app: it listens for its commands and says what it did. */
    private suspend fun AppRun.lamp(): String {
        val owner = ConnectionScope(backgroundScope, config)
        val mqtt = owner.connectMqtt5(transport(Dial("broker.test", 1883)), connect, mqttSettings).fold({ it }, { error("$it") })
        val command =
            mqtt
                .subscribe(TopicFilter.of("lamp/1/set"), QoS.AtLeastOnce) {
                    firstText()
                }.let { (it as SubscribeResult.Acked).value }
        val said = mqtt.publish(TopicName.of("lamp/1/state"), "now $command, token-771".toReadBuffer(), Confirmed.AtLeastOnce)
        return "$command, ${if (said is PublishResult.Acked) "acknowledged" else said.toString()}"
    }

    /** What `recordApp` wrote, in memory. */
    private class Files : AppFiles {
        val written = HashMap<String, ReadBuffer>()
        override val rawDirectory: String get() = "raw"

        override fun write(
            path: String,
            bytes: ReadBuffer,
        ): Boolean {
            val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
            copy.write(bytes, bytes.position(), bytes.remaining())
            copy.resetForRead()
            written[path] = copy
            return true
        }
    }

    /** A broker of 5.0 that answers each kind of packet the same way, and sends the lamp one command. */
    private fun TestScope.broker(): FakeNetwork {
        val net = FakeNetwork(this)
        net.host("broker.test") {
            launch {
                net.bindTcp(BindTo.anyAddress(Port(1883)), net.config()) { serve { brokerOn(this) } }
            }
        }
        return net
    }

    private suspend fun brokerOn(connection: TcpConnection) {
        val got = ArrayList<Int>()
        val _ =
            connection.readEach {
                while (remaining > 0) got += readByte().toInt() and 0xFF
                // Every packet of this app is short: one byte says how long.
                while (got.size >= 2 && got.size >= 2 + got[1]) {
                    val packet = List(2 + got[1]) { got.removeAt(0) }
                    for (answer in answers(packet)) connection.write(bytesOf(answer)).fold({ it }, { error("$it") })
                }
            }
    }

    private fun answers(packet: List<Int>): List<List<Int>> =
        when (packet[0] shr 4) {
            CONNECT -> listOf(listOf(0x20, 3, 0, 0, 0))
            SUBSCRIBE -> {
                val topic = "lamp/1/set".map { it.code }
                val command = listOf(0, topic.size) + topic + listOf(0, 9, 0) + "on, token-771".map { it.code }
                listOf(listOf(0x90, 4, packet[2], packet[3], 0, 1), listOf(0x32, command.size) + command)
            }
            PUBLISH -> {
                val id = 4 + packet[3]
                listOf(listOf(0x40, 2, packet[id], packet[id + 1]))
            }
            UNSUBSCRIBE -> listOf(listOf(0xB0, 4, packet[2], packet[3], 0, 0))
            else -> emptyList()
        }

    private fun bytesOf(packet: List<Int>): ReadBuffer {
        val out = BufferFactory.managed().allocate(packet.size.bytes)
        for (b in packet) out.writeByte(b.toByte())
        out.resetForRead()
        return out
    }

    private val peer = MqttPeer.of(connect)

    /** The app on the broker, recorded: what it wrote to the project. */
    private suspend fun TestScope.recorded(secrets: Secrets = Secrets.None): RecordingSource {
        val files = Files()
        var said = ""
        val made = recordAppOn(broker(), "lamp.rec", peer, secrets = secrets, files = files, where = RunsWhere.Local) { said = lamp() }
        assertEquals("on, token-771, acknowledged", said)
        val saved = assertIs<AppRecorded.Saved>(made, "$made")
        assertTrue("mqtt5-client/1 to" in saved.report && "publish" in saved.report, saved.report)
        return recordingOf(files.written.getValue("lamp.rec"))
    }

    @Test
    fun theAppRunsAgainstItsRecordingWithNoBroker() =
        runTest {
            val file = recorded()
            replayApp(file, peer) {
                assertEquals("on, token-771, acknowledged", lamp())
                assertAllCallsMade()
            }
        }

    @Test
    fun theSessionAloneIsReplayedWithTheProtocol() =
        runTest {
            replayTest(recorded(), MqttProtocol(connect)) { it.assertSameAsRecorded() }
        }

    @Test
    fun aNamedSecretIsGoneFromTheFileAndTheAppSeesItsReplacement() =
        runTest {
            val file = recorded(Secrets.of("token-771"))
            val bytes = file.bytes()
            val text = (bytes.position() until bytes.limit()).map { bytes[it].toInt().toChar() }.joinToString("")
            for (secret in listOf("token-771", "correct horse")) assertTrue(secret !in text, "$secret is in the file")
            replayApp(file, peer) {
                val owner = ConnectionScope(backgroundScope, config)
                assertTrue(owner.toString().isNotEmpty())
                assertEquals("on, xxxxxxxxx", commandOnly())
            }
        }

    /** The first message of this subscription, as text. */
    private suspend fun MqttSubscription.firstText(): String =
        coroutineScope {
            val first = CompletableDeferred<String>()
            val reading = launch { readEach { message -> first.complete(message.payload.readText(message.payload.remaining())) } }
            first.await().also { reading.cancel() }
        }

    /** The part of the app that only listens. */
    private suspend fun AppRun.commandOnly(): String {
        val mqtt =
            ConnectionScope(backgroundScope, config)
                .connectMqtt5(transport(Dial("broker.test", 1883)), connect, mqttSettings)
                .fold({ it }, { error("$it") })
        val got =
            mqtt.subscribe(TopicFilter.of("lamp/1/set"), QoS.AtLeastOnce) {
                firstText()
            }
        return (got as SubscribeResult.Acked).value
    }

    @Test
    fun anAppThatSendsLessThanItDidIsToldWhatNeverCame() =
        runTest {
            val file = recorded()
            val failed =
                assertFailsWith<AppReplayFailed> {
                    replayApp(file, peer) {
                        val mqtt =
                            ConnectionScope(backgroundScope, config)
                                .connectMqtt5(transport(Dial("broker.test", 1883)), connect, mqttSettings)
                                .fold({ it }, { error("$it") })
                        // It never subscribes, so the recorded command is never due.
                        mqtt.publish(TopicName.of("lamp/1/state"), "x".toReadBuffer(), Confirmed.AtLeastOnce)
                    }
                }
            assertTrue("before the broker's next packet" in "$failed", "$failed")
        }

    private companion object {
        const val CONNECT = 1
        const val PUBLISH = 3
        const val SUBSCRIBE = 8
        const val UNSUBSCRIBE = 10
    }
}
