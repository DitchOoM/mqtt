package com.ditchoom.mqtt.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [SessionTable], played row by row: 3.1.1 sections 3.1.2.4 and 3.2.2.2, 5.0 sections 3.1.2.4, 3.1.2.11.2, 3.2.2.1.1 and 3.14.2.2.2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionTableTest {
    @Test
    fun everyCombinationIsInExactlyOneRow() {
        for (ask in Ask.entries) {
            for (story in Story.entries) {
                val rows = SessionTable.rows.count { ask in it.asks && story in it.stories }
                assertEquals(if (story.appliesTo(ask)) 1 else 0, rows, "$ask, $story")
            }
        }
    }

    @Test
    fun everyRowIsWhatTheUserSees() =
        runTest {
            val wrong = ArrayList<String>()
            for (row in SessionTable.rows) {
                for (ask in row.asks) {
                    for (story in row.stories) {
                        val seen = play(ask, story).toString()
                        if (seen != row.sees.toString()) wrong += "$ask, $story: expected ${row.sees}, saw $seen"
                    }
                }
            }
            assertEquals("", wrong.joinToString("\n"))
        }
}
