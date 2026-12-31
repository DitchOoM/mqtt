package fp.v311

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.Confirmed
import com.ditchoom.mqtt.client.connectMqtt
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.connectionScope

/** What an app that only speaks MQTT 3.1.1 does over TCP: connect, publish, subscribe. It names nothing of 5.0. */
suspend fun probe() {
    connectionScope {
        connectMqtt(
            TcpConnection.transport(Dial("broker.example", 1883), ClientTls.Plaintext, config = config),
            Mqtt311Connect("footprint"),
        ) {
            publish(TopicName.of("fp/up"), "reading".toReadBuffer(), Confirmed.AtLeastOnce)
            subscribe(TopicFilter.of("fp/down"), QoS.AtLeastOnce) { granted }
        }
    }
}
