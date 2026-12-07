package io.lanread.app

import io.lanread.app.reader.PageBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.4.64：页面行预算（分页与渲染同源的行高）
 */
class PageBudgetTest {

    @Test
    fun lineHeight_equalsFontSizeTimesSpacing() {
        assertEquals(52f, PageBudget.lineHeightPx(40f, 1.3f), 0.001f)
    }

    @Test
    fun lineHeight_neverZero() {
        assertTrue(PageBudget.lineHeightPx(0f, 1.6f) > 0f)
        assertEquals(1f, PageBudget.lineHeightPx(0f, 1.6f), 0.001f)
    }

    @Test
    fun linesPerPage_floorsToWholeLines() {
        // 行高 52px、可用 520px → 正好 10 行
        assertEquals(10, PageBudget.linesPerPage(520, 52f))
        // 余数不足一行不计
        assertEquals(10, PageBudget.linesPerPage(571, 52f))
    }

    @Test
    fun linesPerPage_minimumOneLine() {
        assertEquals(1, PageBudget.linesPerPage(10, 52f))
        assertEquals(1, PageBudget.linesPerPage(0, 52f))
        assertEquals(1, PageBudget.linesPerPage(520, 0f))
    }
}
