package com.ditchoom.mqtt.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(MqttGeneratedApi::class)
class TopicTextsTest {
    private fun int(text: String) = apiIsDecimal(text, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())

    @Test
    fun onlyTheCanonicalTextOfANumberIsANumber() {
        for (ok in listOf("0", "7", "-7", "42", "2147483647", "-2147483648")) assertTrue(int(ok), ok)
        for (bad in listOf("", "-", "-0", "007", "+7", "1 ", " 1", "1e3", "2147483648", "-2147483649", "99999999999999999999999", "a")) {
            assertFalse(int(bad), "\"$bad\"")
        }
    }

    @Test
    fun aNumberReadsBackExactly() {
        for (n in listOf(0L, 7L, -7L, 2147483647L, -2147483648L, Long.MAX_VALUE, Long.MIN_VALUE)) {
            val text = n.toString()
            assertTrue(apiIsDecimal(text, Long.MIN_VALUE, Long.MAX_VALUE), text)
            assertEquals(n, apiParseDecimal(text))
        }
    }

    @Test
    fun aTextLevelHasNoSeparatorAndIsNotEmpty() {
        assertTrue(apiIsPartText("kitchen"))
        for (bad in listOf("", "a/b", "a+b", "#", "+")) assertFalse(apiIsPartText(bad), "\"$bad\"")
    }
}
