package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

fun hex(s: String): ByteArray {
    val clean = s.filter { !it.isWhitespace() }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

fun bufferOf(bytes: ByteArray): ReadBuffer {
    val b = BufferFactory.Default.allocate(bytes.size.bytes)
    b.writeBytes(bytes, 0, bytes.size)
    b.resetForRead()
    return b
}

fun writable(size: Int): PlatformBuffer = BufferFactory.Default.allocate(size.bytes)

fun PlatformBuffer.written(): ByteArray {
    resetForRead()
    return readByteArray(remaining())
}

/** The NeedAtLeast count, or -1 when ready. */
fun FramePeek.need(): Int = fold({ -1 }, { it })

fun FramePeek.ready(): FixedHeader = fold({ it }, { error("not ready: needs $it") })

inline fun <reified F : DecodeFailure> assertDecodeFails(block: () -> Unit): F {
    val e = assertFailsWith<MqttDecodeException> { block() }
    return assertIs<F>(e.failure)
}

inline fun <reified R : EncodeRefusal> assertEncodeRefused(block: () -> Unit): R {
    val e = assertFailsWith<MqttEncodeException> { block() }
    return assertIs<R>(e.refusal)
}

fun assertBytes(
    expected: ByteArray,
    actual: ByteArray,
) = assertEquals(expected.toHex(), actual.toHex())
