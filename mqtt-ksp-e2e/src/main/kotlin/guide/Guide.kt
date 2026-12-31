package guide

import com.ditchoom.address.Dial
import com.ditchoom.buffer.codec.annotations.PacketType
import com.ditchoom.buffer.codec.annotations.ProtocolMessage
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.IncomingFrom
import com.ditchoom.mqtt.client.Incoming
import com.ditchoom.mqtt.client.Mqtt5
import com.ditchoom.mqtt.client.MqttApi
import com.ditchoom.mqtt.client.Publish
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.Request
import com.ditchoom.mqtt.client.RequestResult
import com.ditchoom.mqtt.client.Subscribe
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.TopicLevel
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.client.readEach
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig

// region messages
@JvmInline
value class RoomId(
    val raw: Int,
)

@ProtocolMessage
data class Reading(
    val celsius: Float,
)

@ProtocolMessage
data class Target(
    val celsius: Float,
)

@ProtocolMessage
sealed interface SetTargetReply {
    @PacketType(1)
    @ProtocolMessage
    data object Done : SetTargetReply

    @PacketType(2)
    @ProtocolMessage
    data class TooHot(
        val limit: Float,
    ) : SetTargetReply
}
// endregion

// region api
@MqttApi
interface Thermostat {
    // Send: the {room} in the topic is the parameter marked @TopicLevel.
    @Publish("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun report(
        @TopicLevel room: RoomId,
        reading: Reading,
    ): PublishResult

    // Receive one room.
    @Subscribe("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun <R> readings(
        @TopicLevel room: RoomId,
        block: suspend Incoming<Reading>.() -> R,
    ): SubscribeResult<R>

    // Receive every room, and learn which room each message came from.
    @Subscribe("home/{room}/temperature", qos = QoS.AtLeastOnce)
    suspend fun <R> allRooms(block: suspend IncomingFrom<RoomId, Reading>.() -> R): SubscribeResult<R>

    // Ask a question and wait for the answer (MQTT 5.0 only).
    @Request("home/{room}/target", qos = QoS.AtLeastOnce)
    suspend fun setTarget(
        @TopicLevel room: RoomId,
        target: Target,
    ): RequestResult<SetTargetReply>
}
// endregion

// region connect
suspend fun ConnectionScope.connect(): Mqtt5 =
    connectMqtt5(
        TcpConnection.transport(Dial("localhost", 1883), ClientTls.Plaintext, config = TransportConfig.Default),
        Mqtt5Connect("thermostat").withKeepAlive(KeepAlive.seconds(30)),
    ).fold({ it }, { error("not opened: $it") })
// endregion

// region handler
/** The rooms that read hotter than [limit]: a handler written against IncomingFrom, so a test can feed it without a broker. */
suspend fun IncomingFrom<RoomId, Reading>.hotRooms(limit: Float): List<RoomId> {
    val hot = ArrayList<RoomId>()
    readEach { room, reading -> if (reading.celsius > limit) hot += room }
    return hot
}
// endregion

// region use
suspend fun use(mqtt: Mqtt5) {
    val home = Thermostat(mqtt)

    when (val sent = home.report(RoomId(1), Reading(21.5f))) {
        is PublishResult.Acked -> println("the broker has it")
        is PublishResult.NotSent -> println("not sent: ${sent.why}")
        else -> println("answered: $sent")
    }

    home.allRooms { println("hot: ${hotRooms(25f)}") }

    when (val answer = home.setTarget(RoomId(1), Target(19f))) {
        is RequestResult.Response ->
            when (val reply = answer.value) {
                SetTargetReply.Done -> println("done")
                is SetTargetReply.TooHot -> println("at most ${reply.limit}")
            }
        else -> println("no answer: $answer")
    }
}
// endregion
