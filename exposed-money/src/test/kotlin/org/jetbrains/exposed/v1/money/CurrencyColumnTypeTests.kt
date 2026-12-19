package org.jetbrains.exposed.v1.money

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class CurrencyColumnTypeTests {
    @Test
    fun testEqualsAndHashCode() {
        val first = CurrencyColumnType()
        val second = CurrencyColumnType()

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())

        second.nullable = true
        assertNotEquals(first, second)
    }
}
