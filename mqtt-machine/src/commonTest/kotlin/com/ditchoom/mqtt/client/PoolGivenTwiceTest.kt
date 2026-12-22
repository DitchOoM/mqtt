package com.ditchoom.mqtt.client

import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class PoolGivenTwiceTest {
    private class Item : Pooled {
        override var nextFree: Pooled? = null
        override val inPool = AtomicInt(0)
    }

    @Test
    fun anObjectGivenBackTwiceFailsAtOnceInsteadOfBeingHandedToTwoTakers() {
        val pool = Pool { Item() }
        val item = pool.take()
        pool.give(item)
        assertFailsWith<IllegalStateException> { pool.give(item) }
        assertSame(item, pool.take())
        pool.give(item)
    }
}
