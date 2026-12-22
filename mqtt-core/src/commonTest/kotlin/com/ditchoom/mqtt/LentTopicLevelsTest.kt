package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The levels of a lent topic read in place, as a generated reader reads them. */
@OptIn(MqttCodecInternals::class)
class LentTopicLevelsTest {
    private fun <R> lent(
        text: String,
        block: (LentTopicName) -> R,
    ): R {
        val buffer = BufferFactory.managed().allocate((text.length * 4).bytes)
        buffer.writeText(text, Charset.UTF8)
        buffer.resetForRead()
        return TopicName.lend(buffer, 0, buffer.limit(), { error("valid: $it") }, block)
    }

    @Test
    fun levelsAreCountedAndReadWithoutCopying() {
        lent("sensors/42/temp") { topic ->
            val text = TopicLevelText()
            assertEquals(3, topic.levelCount())
            assertEquals("sensors", topic.levelAt(0, text).toString())
            assertEquals("42", topic.levelAt(1, text).toString())
            assertEquals(2, text.length)
            assertEquals('4', text[0])
            assertEquals("temp", topic.levelAt(2, text).toString())
        }
    }

    @Test
    fun anEmptyLevelAndASingleLevelAreLevels() {
        lent("a//b") { topic ->
            val text = TopicLevelText()
            assertEquals(3, topic.levelCount())
            assertEquals(0, topic.levelAt(1, text).length)
        }
        lent("solo") { topic -> assertEquals(1, topic.levelCount()) }
    }

    @Test
    fun aLevelThatIsNotAsciiReadsAsNoDigitAndDecodesWhole() {
        lent("caf\u00e9/x") { topic ->
            val text = TopicLevelText()
            topic.levelAt(0, text)
            assertEquals('\uFFFD', text[3])
            assertEquals("caf\u00e9", text.toString())
        }
    }

    @Test
    fun aLevelThatTheTopicHasNotIsRefused() {
        lent("a/b") { topic ->
            assertFailsWith<IndexOutOfBoundsException> { topic.levelAt(2, TopicLevelText()) }
        }
    }

    @Test
    fun aLevelUsedAfterTheBlockThrows() {
        val text = TopicLevelText()
        lent("a/b") { topic -> topic.levelAt(1, text) }
        assertFailsWith<LentTopicAfterScope> { text[0] }
    }
}
