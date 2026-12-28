package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

internal data class OrderKey(
    val shop: Int,
    val order: Long,
)

internal object OrderKeyCodec : Codec<OrderKey> {
    override val wireSize: WireSize = WireSize.exact(12.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: OrderKey,
        context: EncodeContext,
    ) {
        buffer.writeInt(value.shop)
        buffer.writeLong(value.order)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): OrderKey = OrderKey(buffer.readInt(), buffer.readLong())
}

class MessageKeyTests {
    /** [write] and [read] as a codec that says nothing about its size. */
    private class Of<T>(
        private val write: (WriteBuffer, T) -> Unit,
        private val read: (ReadBuffer) -> T,
    ) : Codec<T> {
        override val wireSize: WireSize = WireSize.atLeast(0.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: T,
            context: EncodeContext,
        ) = write(buffer, value)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): T = read(buffer)
    }

    private inline fun <reified P : KeyProblem> refused(make: () -> MessageKey) {
        assertIs<P>(assertFailsWith<InvalidMessageKey> { make() }.problem)
    }

    @Test
    fun keysOfTheSameBytesAreEqual() {
        val key = MessageKey.of(OrderKey(7, 4711), OrderKeyCodec)
        assertEquals(key, MessageKey.of(OrderKey(7, 4711), OrderKeyCodec))
        assertEquals(key.hashCode(), MessageKey.of(OrderKey(7, 4711), OrderKeyCodec).hashCode())
        assertNotEquals(key, MessageKey.of(OrderKey(7, 4712), OrderKeyCodec))
        assertEquals(MessageKey("a"), MessageKey("a"))
        assertNotEquals(MessageKey("a"), MessageKey("ab"))
        assertNotEquals<PublishKey>(MessageKey(""), PublishKey.None)
    }

    @Test
    fun aKeyReadsAsWhatItWasMadeOfAsOftenAsOneLikes() {
        val key = MessageKey.of(OrderKey(7, 4711), OrderKeyCodec)
        repeat(2) { assertEquals(OrderKey(7, 4711), assertIs<KeyRead.Value<OrderKey>>(key.read(OrderKeyCodec)).value) }
        assertEquals(12, key.size)
    }

    /** The class has changed, or it is another one: too few bytes, or some left over. */
    @Test
    fun aCodecThatDoesNotUnderstandTheBytesSaysSo() {
        assertIs<KeyRead.Unreadable>(MessageKey("short").read(OrderKeyCodec))
        assertIs<KeyRead.Unreadable>(MessageKey("thirteen byte").read(OrderKeyCodec))
    }

    @Test
    fun aKeyHasAtMost256Bytes() {
        assertEquals(256, MessageKey("k".repeat(256)).size)
        refused<KeyProblem.TooLong> { MessageKey("k".repeat(257)) }
        refused<KeyProblem.TooLong> { MessageKey("ä".repeat(129)) }
        refused<KeyProblem.TooLong> { MessageKey.of(Unit, Of<Unit>({ out, _ -> repeat(257) { out.writeByte(1) } }, { })) }
    }

    /** With such a codec nothing would be found again; it shows when the key is made. */
    @Test
    fun aCodecThatDoesNotGiveTheSameBytesIsRefused() {
        var turn = 0
        refused<KeyProblem.NotTheSameBytes> {
            MessageKey.of(
                1,
                Of<Int>({ out, it -> out.writeInt(it + turn++) }, {
                    1.also { _ ->
                        it.readInt()
                    }
                }),
            )
        }
        refused<KeyProblem.NotReadBack> { MessageKey.of(1, Of<Int>({ out, it -> out.writeInt(it) }, { it.readByte().toInt() })) }
        refused<KeyProblem.NotReadBack> { MessageKey.of(1, Of<Int>({ out, it -> out.writeInt(it) }, { error("no") })) }
        refused<KeyProblem.NotEncoded> { MessageKey.of(1, Of<Int>({ _, _ -> error("no") }, { 1 })) }
    }

    @Test
    fun aKeyShowsItsSizeAndNotItsContent() = assertEquals("MessageKey(6 B)", MessageKey("secret").toString())
}
