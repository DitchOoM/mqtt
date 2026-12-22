package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.utf8Size
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.MqttText
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicName

/** The parts of a whole PUBLISH that both versions have, read from [ReadBuffer] a recording holds. */
internal class PublishParts private constructor(
    val topic: TopicName,
    val retain: Retain,
    val payload: ReadBuffer,
) {
    companion object {
        private const val RETAIN_BIT = 1

        fun of(
            packet: ReadBuffer,
            view: InboundView,
        ): PublishParts {
            val from = packet.position()
            val payloadAt = from + view.payloadOffset
            return PublishParts(
                TopicName.of(MqttText.read(packet, from + view.topicOffset, view.topicLength)),
                if (view.flags and RETAIN_BIT != 0) Retain.Retained else Retain.NotRetained,
                packet.slice(payloadAt, packet.limit() - payloadAt),
            )
        }
    }
}

/** A CONNECT ends with the user name and then the password, each behind two bytes of length: where they are in one that ends at [end]. */
internal inline fun credentialsAtTheEnd(
    end: Int,
    username: TextProperty,
    password: BinaryProperty,
    each: (from: Int, to: Int) -> Unit,
) {
    var at = end
    if (password is BinaryProperty.Present) {
        val size = password.bytes.remaining()
        each(at - size, at)
        at -= size + 2
    }
    if (username is TextProperty.Present) each(at - username.text.utf8Size(), at)
}
