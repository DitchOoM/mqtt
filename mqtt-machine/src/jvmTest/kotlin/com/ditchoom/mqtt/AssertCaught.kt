package com.ditchoom.mqtt

import org.jetbrains.lincheck.LincheckAssertionError
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * [check] runs Lincheck on a control, a model that is broken on purpose, and must fail for what is broken in it. A model Lincheck takes for
 * hung (a loop of more than 50 turns) fails as well, and would be a control that proves nothing.
 */
internal fun assertCaught(check: () -> Unit): LincheckAssertionError {
    val caught = assertFailsWith<LincheckAssertionError> { check() }
    assertFalse("The execution has hung" in caught.message.orEmpty(), "the control hung, and proves nothing: ${caught.message}")
    return caught
}
