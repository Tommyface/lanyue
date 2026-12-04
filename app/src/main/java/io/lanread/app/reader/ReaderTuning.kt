package io.lanread.app.reader

import kotlin.math.roundToInt

/**
 * 第六批：阅读排版调节纯逻辑——字号/行距/字间距 clamp、步进、进度换算、字体文件校验。
 * 全部为无 Android 依赖的纯函数，便于单元测试（对齐 legado 阅读设置的可调范围）。
 */
object ReaderTuning {
    const val FONT_MIN = 12
    const val FONT_MAX = 40

    const val LINE_MIN = 1.0f
    const val LINE_MAX = 2.0f
    const val LINE_STEP = 0.1f

    const val LETTER_MIN = 0.0f
    const val LETTER_MAX = 0.2f      // em
    const val LETTER_STEP = 0.02f

    fun clampFontSize(v: Int): Int = v.coerceIn(FONT_MIN, FONT_MAX)

    fun fontSizeStep(v: Int, up: Boolean): Int =
        if (up) clampFontSize(v + 1) else clampFontSize(v - 1)

    /** 行距 clamp 到 [1.0, 2.0] 并吸附到 0.1 步进（浮点累积误差修复） */
    fun clampLineSpacing(v: Float): Float {
        val snapped = (v * 10).roundToInt() / 10f
        return snapped.coerceIn(LINE_MIN, LINE_MAX)
    }

    fun lineSpacingStep(v: Float, up: Boolean): Float =
        clampLineSpacing(if (up) v + LINE_STEP else v - LINE_STEP)

    /** 字间距 clamp 到 [0, 0.2] em 并吸附到 0.02 步进 */
    fun clampLetterSpacing(v: Float): Float {
        val snapped = (v * 50).roundToInt() / 50f
        return snapped.coerceIn(LETTER_MIN, LETTER_MAX)
    }

    fun letterSpacingStep(v: Float, up: Boolean): Float =
        clampLetterSpacing(if (up) v + LETTER_STEP else v - LETTER_STEP)

    // ---------- 进度换算 ----------

    /** 百分比（0-100，越界 clamp）→ 章节索引；无章节时恒为 0 */
    fun percentToChapterIndex(percent: Int, chapterCount: Int): Int {
        if (chapterCount <= 0) return 0
        val p = percent.coerceIn(0, 100)
        if (chapterCount == 1) return 0
        return (p.toLong() * (chapterCount - 1) / 100).toInt().coerceIn(0, chapterCount - 1)
    }

    /** 百分比（0-100）→ 章内页索引；无页时恒为 0 */
    fun percentToPageIndex(percent: Int, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        val p = percent.coerceIn(0, 100)
        if (pageCount == 1) return 0
        return (p.toLong() * (pageCount - 1) / 100).toInt().coerceIn(0, pageCount - 1)
    }

    /** 当前章内页 → 全书近似百分比（0-100）；末页恒为 100 */
    fun pageToPercent(page: Int, pageCount: Int, chapter: Int, chapterCount: Int): Int {
        if (chapterCount <= 0 || pageCount <= 0) return 0
        val ch = chapter.coerceIn(0, chapterCount - 1)
        val pg = page.coerceIn(0, pageCount - 1)
        if (ch == chapterCount - 1 && pg == pageCount - 1) return 100
        return ((ch * pageCount + pg) * 100 / (chapterCount * pageCount)).coerceIn(0, 100)
    }

    // ---------- 字体文件校验 ----------

    /**
     * 按魔数校验字体文件头：TTF(00 01 00 00)、TTC(ttcf)、
     * OTF(OTTO)、Apple(true/typ1)。空/截断/其它格式一律视为无效。
     */
    fun isFontMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val tag0 = b(bytes[0])
        val tag1 = b(bytes[1])
        val tag2 = b(bytes[2])
        val tag3 = b(bytes[3])
        if (tag0 == 0 && tag1 == 1 && tag2 == 0 && tag3 == 0) return true   // TTF
        if (tag0 == 0x74 && tag1 == 0x74 && tag2 == 0x63 && tag3 == 0x66) return true // ttcf
        if (tag0 == 0x4F && tag1 == 0x54 && tag2 == 0x54 && tag3 == 0x4F) return true // OTTO
        if (tag0 == 0x74 && tag1 == 0x72 && tag2 == 0x75 && tag3 == 0x65) return true // true
        if (tag0 == 0x74 && tag1 == 0x79 && tag2 == 0x70 && tag3 == 0x31) return true // typ1
        return false
    }

    private fun b(v: Byte): Int = v.toInt() and 0xFF
}
