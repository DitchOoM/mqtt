package com.ditchoom.mqtt.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The docs page about sessions shows the table the tests play, row for row. */
class SessionTableInDocsTest {
    @Test
    fun thePageHasEveryRowAsTested() {
        val page = File("../docs/docs/core-concepts/sessions.md").readLines()
        val head = page.indexOfFirst { it.startsWith("| You ask |") }
        val shown = page.drop(head + 2).takeWhile { it.startsWith("|") }
        assertEquals(SessionTable.rows.joinToString("\n") { it.markdown() }, shown.joinToString("\n"))
    }
}
