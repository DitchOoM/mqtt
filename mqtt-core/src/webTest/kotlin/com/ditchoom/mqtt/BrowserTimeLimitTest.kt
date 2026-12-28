package com.ditchoom.mqtt

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Karma handed to Mocha in milliseconds, 0 when it handed nothing (Mocha then stops a test after 2 s), -1 outside Karma (Node). */
@OptIn(ExperimentalWasmJsInterop::class)
private fun karmaMochaTimeout(): Int =
    js(
        "(typeof __karma__ === 'undefined') ? -1 : ((__karma__.config && __karma__.config.mocha && __karma__.config.mocha.timeout) || 0)",
    )

/** The time limit of `gradle/karma/mocha.js` reaches the runner of the browser tests. On Node there is no Karma to ask. */
class BrowserTimeLimitTest {
    @Test
    fun karmaPassesOurTimeLimitToMocha() {
        val limit = karmaMochaTimeout()
        if (limit != -1) assertEquals(120_000, limit)
    }
}
