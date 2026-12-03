package io.lanread.app

import io.lanread.app.source.ChapterAlign
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterAlignTest {

    @Test
    fun `exact title match`() {
        val titles = listOf("第一章 开端", "第二章 迷雾", "第三章")
        assertEquals(1, ChapterAlign.align(0, "第二章 迷雾", titles))
    }

    @Test
    fun `normalized title match ignores decoration`() {
        val titles = listOf("第1章 开端", "第二章 迷雾")
        assertEquals(0, ChapterAlign.align(3, "第 1 章:开端", titles))
        assertEquals(0, ChapterAlign.align(0, "第二章迷雾", listOf("第二章 迷雾")))
    }

    @Test
    fun `index fallback when no title match`() {
        val titles = listOf("a", "b", "c")
        assertEquals(2, ChapterAlign.align(2, "unknown-title", titles))
    }

    @Test
    fun `clamps out of range index to zero`() {
        val titles = listOf("a", "b")
        assertEquals(0, ChapterAlign.align(9, "nope", titles))
        assertEquals(0, ChapterAlign.align(0, "", titles))
    }

    @Test
    fun `empty target toc`() {
        assertEquals(0, ChapterAlign.align(5, "t", emptyList()))
    }
}
