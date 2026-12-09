package com.ditchoom.mqtt.controlpacket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize

/**
 * A topic name's UTF-8 bytes (the region a `@LengthPrefixed` field bounds): validated in one pass while decoding, so a
 * malformed PUBLISH topic is refused when it arrives (§3.3.2.1), and kept as an owned [TopicName].
 */
object TopicNameCodec : Codec<TopicName> {
    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): TopicName {
        val at = buffer.position()
        val length = buffer.remaining()
        return TopicName.parse(buffer, at, length).fold(
            { name ->
                buffer.position(at + length)
                name
            },
            { why ->
                throw DecodeException(
                    fieldPath = "TopicName",
                    bufferPosition = at,
                    expected = "a topic name (no wildcards, 1..65535 bytes of UTF-8)",
                    actual = why.toString(),
                )
            },
        )
    }

    override fun encode(
        buffer: WriteBuffer,
        value: TopicName,
        context: EncodeContext,
    ) = value.writeUtf8To(buffer)

    override fun wireSize(
        value: TopicName,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.utf8Length)
}
