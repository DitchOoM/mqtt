package sample

import com.ditchoom.buffer.codec.annotations.PacketType
import com.ditchoom.buffer.codec.annotations.ProtocolMessage
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.client.Incoming
import com.ditchoom.mqtt.client.IncomingFrom
import com.ditchoom.mqtt.client.MqttApi
import com.ditchoom.mqtt.client.Publish
import com.ditchoom.mqtt.client.PublishHandle
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.Qos0PublishResult
import com.ditchoom.mqtt.client.Request
import com.ditchoom.mqtt.client.RequestResult
import com.ditchoom.mqtt.client.Subscribe
import com.ditchoom.mqtt.client.SubscribeResult
import com.ditchoom.mqtt.client.TopicLevel

@JvmInline value class SensorId(
    val raw: Int,
)

@JvmInline value class BuildingId(
    val raw: Int,
)

data class Place(
    val building: BuildingId,
    val sensor: SensorId,
)

@ProtocolMessage
data class Reading(
    val celsius: Float,
    val atSeconds: Int,
)

@ProtocolMessage
data class Battery(
    val percent: Int,
)

@ProtocolMessage
data class Calibration(
    val offset: Float,
)

@ProtocolMessage
sealed interface CalibrateReply {
    @PacketType(1)
    @ProtocolMessage
    data class Calibrated(
        val drift: Float,
    ) : CalibrateReply

    @PacketType(2)
    @ProtocolMessage
    data object NoSuchSensor : CalibrateReply

    @PacketType(3)
    @ProtocolMessage
    data class Busy(
        val seconds: Int,
    ) : CalibrateReply
}

@MqttApi
interface SensorApi {
    @Publish("sensors/{id}/temp", qos = QoS.AtLeastOnce)
    suspend fun report(
        @TopicLevel id: SensorId,
        reading: Reading,
    ): PublishResult.Settled

    @Publish("sensors/{id}/battery", qos = QoS.AtMostOnce)
    suspend fun battery(
        @TopicLevel id: SensorId,
        level: Battery,
    ): Qos0PublishResult

    @Subscribe("sensors/{id}/temp", qos = QoS.AtLeastOnce)
    suspend fun <R> readings(
        @TopicLevel id: SensorId,
        block: suspend Incoming<Reading>.() -> R,
    ): SubscribeResult<R>

    @Subscribe("sensors/+/temp", qos = QoS.AtLeastOnce)
    suspend fun <R> allReadings(block: suspend Incoming<Reading>.() -> R): SubscribeResult<R>

    @Subscribe("sensors/{id}/battery", qos = QoS.AtLeastOnce)
    suspend fun <R> batteries(block: suspend IncomingFrom<SensorId, Battery>.() -> R): SubscribeResult<R>

    @Subscribe("buildings/{building}/sensors/{sensor}/temp", qos = QoS.AtLeastOnce)
    suspend fun <R> readingsAt(block: suspend IncomingFrom<Place, Reading>.() -> R): SubscribeResult<R>

    @Publish("buildings/{building}/sensors/{sensor}/temp", qos = QoS.AtLeastOnce)
    suspend fun reportAt(
        @TopicLevel building: BuildingId,
        @TopicLevel sensor: SensorId,
        reading: Reading,
    ): PublishResult.Settled

    @Publish("sensors/{id}/firmware", qos = QoS.ExactlyOnce)
    suspend fun firmware(
        @TopicLevel id: SensorId,
        image: Calibration,
    ): PublishHandle<PublishResult.Settled>

    @Request("sensors/{id}/calibrate", qos = QoS.AtLeastOnce)
    suspend fun calibrate(
        @TopicLevel id: SensorId,
        by: Calibration,
    ): RequestResult<CalibrateReply>
}
