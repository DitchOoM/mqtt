package smoke

import com.ditchoom.mqtt.client.Mqtt
import com.ditchoom.mqtt.client.PublishResult
import com.ditchoom.mqtt.client.connectMqtt5
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.transport.connectionScope

// SHARED Apple code: this source set is compiled as metadata for macOS, iOS and tvOS together, against the shared Apple metadata of
// the published klibs. An API that only one Apple target's klib shows (socket alpha21's `NetworkMonitor.apple()` was one, for
// WebRTC) fails here, not in a consumer's build. It calls the client, the same functions the Readme does.
suspend fun appleConnect5() {
    connectionScope {
        connectMqtt5("mqtt://broker.example.com", Mqtt5Connect("sensor-7"))
            .fold({ it }, { error("not opened: $it") })
    }
}

suspend fun applePublish(mqtt: Mqtt<PublishResult.Settled>) = publishes(mqtt)
