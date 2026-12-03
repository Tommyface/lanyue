package io.lanread.app

import io.lanread.app.shelf.clampCacheAhead
import io.lanread.app.shelf.planPrefetch
import org.junit.Assert.assertEquals
import org.junit.Test

class CachePlannerTest {

    @Test
    fun `plans next N uncached chapters in ascending order`() {
        assertEquals(listOf(1, 2, 3, 4, 5), planPrefetch(0, 100, 5, emptySet()))
    }

    @Test
    fun `skips already cached chapters`() {
        assertEquals(listOf(2, 4), planPrefetch(0, 100, 5, setOf(1, 3, 5)))
    }

    @Test
    fun `stops at toc end`() {
        assertEquals(listOf(8, 9), planPrefetch(7, 10, 5, emptySet()))
    }

    @Test
    fun `empty result at book end`() {
        assertEquals(emptyList<Int>(), planPrefetch(9, 10, 5, emptySet()))
    }

    @Test
    fun `empty result for empty toc`() {
        assertEquals(emptyList<Int>(), planPrefetch(0, 0, 5, emptySet()))
    }

    @Test
    fun `clamps setting into supported range`() {
        assertEquals(1, clampCacheAhead(0))
        assertEquals(20, clampCacheAhead(999))
        assertEquals(7, clampCacheAhead(7))
    }
}
