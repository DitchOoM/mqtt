@file:OptIn(MqttCodecInternals::class)

package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.MqttText
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.client.MqttMessage
import com.ditchoom.mqtt.client.managedCopy
import kotlin.jvm.JvmInline

/** The 5.0 properties [this] message was published with. A message of a 3.1.1 client has none. */
public val MqttMessage.properties5: LentPublishProperties get() = LentPublishProperties(this)

/**
 * The properties of a received PUBLISH (§3.3.2.3) that its publisher set, lent as the message is: valid until its handler returns.
 * Each is looked up in the received bytes when it is asked for; nothing is read, copied or allocated for a message whose properties
 * nobody asks for. [copied] makes a [PublishProperties] to keep. The Topic Alias and the Subscription Identifiers are between the
 * server and this client, which has used them, and are not shown.
 */
@JvmInline
public value class LentPublishProperties internal constructor(
    private val message: MqttMessage,
) {
    public val payloadFormat: PayloadFormat
        get() =
            find(PAYLOAD_FORMAT, { PayloadFormat.Unspecified }) { input, at, _ ->
                if (input[at].toInt() ==
                    1
                ) {
                    PayloadFormat.Utf8
                } else {
                    PayloadFormat.Unspecified
                }
            }

    /** What was left of the message's lifetime when the server sent it (§3.3.2.3.3). */
    public val messageExpiry: Interval
        get() =
            find(MESSAGE_EXPIRY, { Interval.Absent }) { input, at, _ ->
                Interval.wire((u16(input, at).toLong() shl 16) or u16(input, at + 2).toLong())
            }

    /** Allocates the string. */
    public val contentType: TextProperty get() = text(CONTENT_TYPE)

    /** Where the publisher wants a response; [TextProperty.Absent] for a message that is no request. Allocates the string. */
    public val responseTopic: TextProperty get() = text(RESPONSE_TOPIC)

    /** Allocates the pairs. */
    public val userProperties: UserProperties
        get() {
            var pairs = UserProperties.Empty
            walk { id, input, at, _ ->
                if (id == USER_PROPERTY) {
                    val name = u16(input, at)
                    val valueAt = at + 2 + name
                    pairs = pairs.plus(MqttText.read(input, at + 2, name), MqttText.read(input, valueAt + 2, u16(input, valueAt)))
                }
                true
            }
            return pairs
        }

    /**
     * Runs [present] with the Correlation Data, lent: the received bytes from its position to its limit, valid inside [present] only.
     * [absent] when the message has none. Nothing is copied.
     */
    public fun <R> correlationData(
        absent: () -> R,
        present: (ReadBuffer) -> R,
    ): R =
        find(CORRELATION_DATA, absent) { input, at, size ->
            val limit = input.limit()
            val position = input.position()
            input.position(at)
            input.setLimit(at + size)
            try {
                present(input)
            } finally {
                input.setLimit(limit)
                input.position(position)
            }
        }

    /** All of them, owned: the Correlation Data in garbage-collected memory. They may be kept, and published with. */
    public fun copied(): PublishProperties =
        PublishProperties.None
            .withPayloadFormat(payloadFormat)
            .withMessageExpiry(messageExpiry)
            .withContentType(contentType)
            .withResponseTopic(responseTopic)
            .withCorrelationData(correlationData({ BinaryProperty.Absent }, { BinaryProperty.Present(managedCopy(it)) }))
            .withUserProperties(userProperties)

    override fun toString(): String = "LentPublishProperties($payloadFormat, $messageExpiry)"

    private fun text(id: Int): TextProperty =
        find(id, { TextProperty.Absent }) { input, at, size -> TextProperty.Present(MqttText.read(input, at, size)) }

    private inline fun <R> find(
        wanted: Int,
        absent: () -> R,
        found: (input: ReadBuffer, at: Int, size: Int) -> R,
    ): R {
        var valueAt = -1
        var valueSize = 0
        val input = message.received
        walk { id, _, at, size ->
            if (id == wanted) {
                valueAt = at
                valueSize = size
            }
            id != wanted
        }
        return if (valueAt < 0) absent() else found(input, valueAt, valueSize)
    }

    /**
     * Each property of the block, which was checked when the packet was read (§2.2.2.2): its identifier, and where its value is. A
     * length-prefixed value is given without its two length bytes; a user property starts at its name's. Stops when [each] answers false.
     */
    private inline fun walk(each: (id: Int, input: ReadBuffer, at: Int, size: Int) -> Boolean) {
        val input = message.received
        var at = message.propertiesAt
        val end = message.propertiesEnd
        if (at == end) return
        while (input[at].toInt() < 0) at++ // the block's own length, a variable byte integer
        at++
        while (at < end) {
            val id = input[at].toInt()
            at++
            var valueAt = at
            val size: Int
            when (id) {
                PAYLOAD_FORMAT -> size = 1
                TOPIC_ALIAS -> size = 2
                MESSAGE_EXPIRY -> size = 4
                CONTENT_TYPE, RESPONSE_TOPIC, CORRELATION_DATA -> {
                    size = u16(input, at)
                    valueAt = at + 2
                }
                USER_PROPERTY -> {
                    val name = u16(input, at)
                    size = 4 + name + u16(input, at + 2 + name)
                }
                SUBSCRIPTION_ID -> {
                    var n = 1
                    while (input[at + n - 1].toInt() < 0) n++
                    size = n
                }
                else -> return
            }
            if (!each(id, input, valueAt, size)) return
            at = valueAt + size
        }
    }

    private fun u16(
        input: ReadBuffer,
        at: Int,
    ): Int = ((input[at].toInt() and 0xFF) shl 8) or (input[at + 1].toInt() and 0xFF)

    private companion object {
        const val PAYLOAD_FORMAT = 0x01
        const val MESSAGE_EXPIRY = 0x02
        const val CONTENT_TYPE = 0x03
        const val RESPONSE_TOPIC = 0x08
        const val CORRELATION_DATA = 0x09
        const val SUBSCRIPTION_ID = 0x0B
        const val TOPIC_ALIAS = 0x23
        const val USER_PROPERTY = 0x26
    }
}
