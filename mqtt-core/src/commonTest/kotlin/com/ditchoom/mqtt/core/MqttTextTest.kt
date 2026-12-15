package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlin.test.Test
import kotlin.test.assertEquals

class MqttTextTest {
    private fun validate(
        bytes: ByteArray,
        kind: TextKind,
    ) {
        // two bytes of padding either side: validation must use absolute indices only
        val input = bufferOf(hex("eeee") + bytes + hex("eeee"))
        input.position(1)
        MqttText.validate(input, 2, bytes.size, WireField.TopicName, kind)
        assertEquals(1, input.position())
    }

    private fun problemOf(
        bytes: ByteArray,
        kind: TextKind,
    ): TextProblem {
        val f = assertDecodeFails<DecodeFailure.InvalidText> { validate(bytes, kind) }
        assertEquals(WireField.TopicName, f.field)
        return f.problem
    }

    @Test
    fun wellFormedUtf8Passes() {
        for (s in listOf("", "a/b", "é", "€", "日本語", "😀", "\u007F", "￿", "퟿", "")) {
            validate(s.encodeToByteArray(), TextKind.Plain)
            assertEquals(s.encodeToByteArray().size, MqttText.size(s, WireField.ClientId, TextKind.Plain))
        }
        validate(hex("f48fbfbf"), TextKind.Plain) // U+10FFFF
    }

    @Test
    fun illFormedUtf8IsRefused() {
        val bad =
            listOf(
                "c0af", // overlong '/'
                "c1bf", // overlong
                "e080af", // overlong 3-byte
                "f08080af", // overlong 4-byte
                "eda080", // surrogate D800
                "edbfbf", // surrogate DFFF
                "f4908080", // past U+10FFFF
                "f5808080",
                "ff",
                "80", // lone continuation
                "c3", // truncated 2-byte
                "e282", // truncated 3-byte
                "f09f98", // truncated 4-byte
                "c328", // bad continuation
                "e228a1",
                "f0289f98",
            )
        for (b in bad) assertEquals(TextProblem.IllFormed, problemOf(hex(b), TextKind.Plain), b)
    }

    @Test
    fun nullCharacterIsRefused() {
        assertEquals(TextProblem.NullCharacter, problemOf(hex("610062"), TextKind.Plain))
        val r = assertEncodeRefused<EncodeRefusal.InvalidText> { MqttText.size("a\u0000b", WireField.ClientId, TextKind.Plain) }
        assertEquals(TextProblem.NullCharacter, r.problem)
        assertEquals(WireField.ClientId, r.field)
    }

    @Test
    fun wildcardsInTopicNames() {
        for (t in listOf("a/+", "#", "a/#", "sp+rt")) {
            assertEquals(TextProblem.WildcardInTopicName, problemOf(t.encodeToByteArray(), TextKind.TopicName), t)
            assertEquals(
                TextProblem.WildcardInTopicName,
                assertEncodeRefused<EncodeRefusal.InvalidText> { MqttText.size(t, WireField.TopicName, TextKind.TopicName) }.problem,
            )
        }
        validate("a/b/c".encodeToByteArray(), TextKind.TopicName)
        validate("".encodeToByteArray(), TextKind.TopicName)
    }

    @Test
    fun topicFilters() {
        for (ok in listOf("+/+/#", "#", "+", "a/+/b", "/", "a//b", "+/", "/#", "sport/tennis/#")) {
            validate(ok.encodeToByteArray(), TextKind.TopicFilter)
            assertEquals(ok.length, MqttText.size(ok, WireField.TopicFilter, TextKind.TopicFilter))
        }
        for (bad in listOf("a+", "#/a", "a/#b", "a#", "+a", "a/b+/c", "##", "++")) {
            assertEquals(TextProblem.MisplacedWildcard, problemOf(bad.encodeToByteArray(), TextKind.TopicFilter), bad)
            assertEquals(
                TextProblem.MisplacedWildcard,
                assertEncodeRefused<EncodeRefusal.InvalidText> { MqttText.size(bad, WireField.TopicFilter, TextKind.TopicFilter) }.problem,
                bad,
            )
        }
        assertEquals(TextProblem.Empty, problemOf(ByteArray(0), TextKind.TopicFilter))
        assertEquals(
            TextProblem.Empty,
            assertEncodeRefused<EncodeRefusal.InvalidText> { MqttText.size("", WireField.TopicFilter, TextKind.TopicFilter) }.problem,
        )
    }

    @Test
    fun sizeRefusals() {
        // Built from char codes: Kotlin/JS can compile a lone-surrogate literal to "?" depending on cache state.
        val high = 0xD83D.toChar()
        val low = 0xDE00.toChar()
        for (s in listOf("$high", "a$low", "$low$high", "x${high}y")) {
            assertEquals(
                TextProblem.IllFormed,
                assertEncodeRefused<EncodeRefusal.InvalidText> { MqttText.size(s, WireField.Username, TextKind.Plain) }.problem,
            )
        }
        assertEquals(65535, MqttText.size("a".repeat(65535), WireField.ClientId, TextKind.Plain))
        val tooLong =
            assertEncodeRefused<EncodeRefusal.TextTooLong> { MqttText.size("a".repeat(65536), WireField.ClientId, TextKind.Plain) }
        assertEquals(65536, tooLong.bytes)
        assertEquals(WireField.ClientId, tooLong.field)
        val wide = assertEncodeRefused<EncodeRefusal.TextTooLong> { MqttText.size("é".repeat(32768), WireField.ClientId, TextKind.Plain) }
        assertEquals(65536, wide.bytes)
    }

    @Test
    fun writeAndReadBack() {
        val text = "a/é/😀"
        val size = MqttText.size(text, WireField.TopicName, TextKind.TopicName)
        val out = writable(2 + size)
        MqttText.write(out, text, size)
        val bytes = out.written()
        assertEquals(size, ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF))
        val input = bufferOf(bytes)
        assertEquals(text, MqttText.read(input, 2, size))
        assertEquals(0, input.position())
        val copy = context(BufferFactory.Default) { MqttText.copy(input, 2, size) }
        assertEquals(size, copy.remaining())
        assertEquals(0, input.position())
        assertEquals(bytes.size, input.limit())
    }

    @Test
    fun binaryRefusal() {
        val big = bufferOf(ByteArray(65536))
        val r = assertEncodeRefused<EncodeRefusal.BinaryTooLong> { MqttText.binarySize(big, WireField.Password) }
        assertEquals(65536, r.bytes)
        assertEquals(65535, MqttText.binarySize(bufferOf(ByteArray(65535)), WireField.Password))
    }
}
