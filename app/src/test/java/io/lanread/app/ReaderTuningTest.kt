package io.lanread.app

import io.lanread.app.reader.ReaderTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTuningTest {

    // ---------- 字号 ----------

    @Test
    fun `font size clamped to 12-40`() {
        assertEquals(12, ReaderTuning.clampFontSize(0))
        assertEquals(12, ReaderTuning.clampFontSize(12))
        assertEquals(18, ReaderTuning.clampFontSize(18))
        assertEquals(40, ReaderTuning.clampFontSize(40))
        assertEquals(40, ReaderTuning.clampFontSize(99))
    }

    @Test
    fun `font size step saturates at bounds`() {
        assertEquals(12, ReaderTuning.fontSizeStep(12, false))
        assertEquals(13, ReaderTuning.fontSizeStep(12, true))
        assertEquals(40, ReaderTuning.fontSizeStep(40, true))
        assertEquals(39, ReaderTuning.fontSizeStep(40, false))
    }

    // ---------- 行距 ----------

    @Test
    fun `line spacing clamped to 1_0-2_0 and snapped to 0_1`() {
        assertEquals(1.0f, ReaderTuning.clampLineSpacing(0.35f), 0.0001f)
        assertEquals(1.0f, ReaderTuning.clampLineSpacing(1.04f), 0.0001f)
        assertEquals(1.1f, ReaderTuning.clampLineSpacing(1.06f), 0.0001f)
        assertEquals(2.0f, ReaderTuning.clampLineSpacing(2.04f), 0.0001f)
        assertEquals(1.6f, ReaderTuning.clampLineSpacing(1.6f), 0.0001f)
    }

    @Test
    fun `line spacing step respects 0_1 increment and bounds`() {
        assertEquals(1.0f, ReaderTuning.lineSpacingStep(1.0f, false), 0.0001f)
        assertEquals(1.1f, ReaderTuning.lineSpacingStep(1.0f, true), 0.0001f)
        assertEquals(2.0f, ReaderTuning.lineSpacingStep(2.0f, true), 0.0001f)
        assertEquals(1.9f, ReaderTuning.lineSpacingStep(2.0f, false), 0.0001f)
    }

    // ---------- 字间距 ----------

    @Test
    fun `letter spacing clamped to 0-0_2 em`() {
        assertEquals(0f, ReaderTuning.clampLetterSpacing(-0.5f), 0.0001f)
        assertEquals(0.1f, ReaderTuning.clampLetterSpacing(0.1f), 0.0001f)
        assertEquals(0.2f, ReaderTuning.clampLetterSpacing(0.3f), 0.0001f)
    }

    @Test
    fun `letter spacing step respects 0_02 increment and bounds`() {
        assertEquals(0f, ReaderTuning.letterSpacingStep(0f, false), 0.0001f)
        assertEquals(0.02f, ReaderTuning.letterSpacingStep(0f, true), 0.0001f)
        assertEquals(0.2f, ReaderTuning.letterSpacingStep(0.2f, true), 0.0001f)
        assertEquals(0.18f, ReaderTuning.letterSpacingStep(0.2f, false), 0.0001f)
    }

    // ---------- 进度换算 ----------

    @Test
    fun `percent to chapter index across the book`() {
        val count = 101  // 每百分比 1 章，便于直查
        assertEquals(0, ReaderTuning.percentToChapterIndex(0, count))
        assertEquals(50, ReaderTuning.percentToChapterIndex(50, count))
        assertEquals(100, ReaderTuning.percentToChapterIndex(100, count))
    }

    @Test
    fun `percent to chapter index clamps input and output`() {
        assertEquals(0, ReaderTuning.percentToChapterIndex(-5, 10))
        assertEquals(9, ReaderTuning.percentToChapterIndex(200, 10))
        assertEquals(0, ReaderTuning.percentToChapterIndex(50, 0))
        assertEquals(0, ReaderTuning.percentToChapterIndex(50, 1))
    }

    @Test
    fun `percent to page index within chapter`() {
        assertEquals(0, ReaderTuning.percentToPageIndex(0, 11))
        assertEquals(5, ReaderTuning.percentToPageIndex(50, 11))
        assertEquals(10, ReaderTuning.percentToPageIndex(100, 11))
        assertEquals(0, ReaderTuning.percentToPageIndex(50, 0))
        assertEquals(7, ReaderTuning.percentToPageIndex(300, 8))
    }

    @Test
    fun `page to percent round trip within bounds`() {
        val p = ReaderTuning.pageToPercent(5, 11, 50, 101)
        assertTrue(p in 0..100)
        assertEquals(0, ReaderTuning.pageToPercent(0, 0, 0, 0))
        assertEquals(100, ReaderTuning.pageToPercent(10, 11, 100, 101))
    }

    // ---------- 字体文件校验 ----------

    private fun header(vararg b: Int) = b.map { it.toByte() }.toByteArray()

    @Test
    fun `valid font magics accepted`() {
        assertTrue(ReaderTuning.isFontMagic(header(0x00, 0x01, 0x00, 0x00)))   // TTF
        assertTrue(ReaderTuning.isFontMagic(header(0x4F, 0x54, 0x54, 0x4F)))  // OTTO (OTF)
        assertTrue(ReaderTuning.isFontMagic(header(0x74, 0x74, 0x63, 0x66)))  // ttcf (TTC)
        assertTrue(ReaderTuning.isFontMagic(header(0x74, 0x72, 0x75, 0x65)))  // true (Apple)
        assertTrue(ReaderTuning.isFontMagic(header(0x74, 0x79, 0x70, 0x31)))  // typ1
    }

    @Test
    fun `invalid font data rejected`() {
        assertFalse(ReaderTuning.isFontMagic(header(0x89, 0x50, 0x4E, 0x47)))  // PNG
        assertFalse(ReaderTuning.isFontMagic(header(0x25, 0x50, 0x44, 0x46)))  // PDF
        assertFalse(ReaderTuning.isFontMagic(header(0x00, 0x01, 0x00)))        // 截断
        assertFalse(ReaderTuning.isFontMagic(ByteArray(0)))
        assertFalse(ReaderTuning.isFontMagic("this is plain text".toByteArray().copyOf(4)))
    }
}
