package com.csbench.app.bench

import com.csbench.app.data.SavedConfigStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SavedConfigTest {
    @Test
    fun sameContentProducesSameId() {
        assertEquals(SavedConfigStore.idOf("proxies: []"), SavedConfigStore.idOf("proxies: []"))
    }

    @Test
    fun differentContentProducesDifferentId() {
        assertNotEquals(SavedConfigStore.idOf("proxies: [a]"), SavedConfigStore.idOf("proxies: [b]"))
    }

    @Test
    fun idIsStableHexPrefix() {
        val id = SavedConfigStore.idOf("x")
        assertEquals(32, id.length)
        assertTrue(id.all { it in "0123456789abcdef" })
    }

    private fun assertTrue(v: Boolean) {
        assert(v)
    }
}
