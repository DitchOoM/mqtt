package com.ditchoom.mqtt.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TopicTests {
    @Test
    fun multiLevelWildcard() {
        val filter = TopicFilter.of("sport/tennis/player1/#")
        assertEquals(filter.toString(), "sport/tennis/player1/#")
        assertTrue(filter.matches(TopicName.of("sport/tennis/player1")))
        assertTrue(filter.matches(TopicName.of("sport/tennis/player1/ranking")))
        assertTrue(
            filter.matches(TopicName.of("sport/tennis/player1/score/wimbledon")),
        )

        assertFailsWith(InvalidTopicException::class) {
            TopicName.of("sport/tennis#")
        }
        assertFailsWith(InvalidTopicException::class) {
            TopicFilter.of("sport/tennis/#/ranking")
        }
    }

    @Test
    fun singleLevelWildcard() {
        assertEquals(TopicFilter.of("/test/hello/").toString(), "/test/hello/")
        val shortFilter = TopicFilter.of("sport/+")
        assertEquals(shortFilter.toString(), "sport/+")
        assertFalse(shortFilter.matches(TopicName.of("sport")))
        assertTrue(shortFilter.matches(TopicName.of("sport/")))

        val filter = TopicFilter.of("sport/tennis/+")
        assertEquals(filter.toString(), "sport/tennis/+")
        assertTrue(filter.matches(TopicName.of("sport/tennis/player1")))
        assertTrue(filter.matches(TopicName.of("sport/tennis/player2")))
        assertFalse(filter.matches(TopicName.of("sport/tennis/player1/ranking")))
        assertNotNull(TopicFilter.of("+"))
        assertNotNull(TopicFilter.of("+/tennis/#"))
        assertFailsWith(InvalidTopicException::class) {
            TopicFilter.of("sport+")
        }
        assertNotNull(TopicFilter.of("sport/+/player1"))

        val financeTopic = TopicName.of("/finance")
        assertEquals(financeTopic.toString(), "/finance")
        assertTrue(TopicFilter.of("+/+").matches(financeTopic))
        assertTrue(TopicFilter.of("/+").matches(financeTopic))
        assertFalse(TopicFilter.of("+").matches(financeTopic))
    }

    @Test
    fun topicNameRejectsWildcards() {
        assertFailsWith(InvalidTopicException::class) { TopicName.of("sensors/+/data") }
        assertFailsWith(InvalidTopicException::class) { TopicName.of("sensors/#") }
        assertFailsWith(InvalidTopicException::class) { TopicName.of("+") }
        assertFailsWith(InvalidTopicException::class) { TopicName.of("#") }
    }

    @Test
    fun topicFilterAcceptsWildcards() {
        assertNotNull(TopicFilter.of("sensors/+/data"))
        assertNotNull(TopicFilter.of("sensors/#"))
        assertNotNull(TopicFilter.of("+"))
        assertNotNull(TopicFilter.of("#"))
    }

    @Test
    fun equality() {
        val name1 = TopicName.of("a/b/c")
        val name2 = TopicName.of("a/b/c")
        assertEquals(name1, name2)
        assertEquals(name1.hashCode(), name2.hashCode())

        val filter1 = TopicFilter.of("a/+/c")
        val filter2 = TopicFilter.of("a/+/c")
        assertEquals(filter1, filter2)
        assertEquals(filter1.hashCode(), filter2.hashCode())

        // TopicName and TopicFilter are never equal even with same string
        assertFalse(name1.equals(TopicFilter.of("a/b/c")))
    }
}
