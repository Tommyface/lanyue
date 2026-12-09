package io.lanread.app.ui

import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import io.lanread.app.data.BookEntity
import io.lanread.app.reader.Paginator
import io.lanread.app.reader.ReaderChapter

// 第六批：正文排版（字号/行距/字间距/字体）统一样式
// v0.4.64：显式关闭字体附加内边距，与分页 StaticLayout(includePad=false) 对齐
internal fun readerBodyStyle(
    fontFamily: FontFamily,
    fontSize: Float,
    lineSpacing: Float,
    letterSpacingEm: Float
): TextStyle = TextStyle(
    fontFamily = fontFamily,
    fontSize = fontSize.sp,
    lineHeight = (fontSize * lineSpacing).sp,
    letterSpacing = (fontSize * letterSpacingEm).sp,
    platformStyle = PlatformTextStyle(includeFontPadding = false)
)

// v0.4.64：分页画笔必须与渲染样式同源——字号走 sp（含系统字体缩放）、
// 字间距按 em 同步，否则分页宽度与实际断行不一致，页底会空出几行。
internal fun readerTextPaint(
    density: Density,
    fontSize: Float,
    letterSpacingEm: Float,
    typeface: Typeface?
): TextPaint = TextPaint().apply {
    textSize = with(density) { fontSize.sp.toPx() }
    this.typeface = typeface ?: Typeface.DEFAULT
    letterSpacing = letterSpacingEm
    isAntiAlias = true
}

// v0.4.28：分页基于净化后的正文，取页必须同源，否则净化后长度错位
// v0.4.64：去掉页首尾换行——否则页顶/页底会多出空白行，挤占正文行预算
internal fun readerPageText(
    displayContent: String,
    pages: List<Paginator.Page>,
    i: Int
): String {
    if (pages.isEmpty()) return ""
    val idx = i.coerceIn(0, pages.size - 1)
    return displayContent.substring(pages[idx].start, pages[idx].end).trim('\n')
}

// 第五批：本地书全局字符位置（章内页起始偏移 + 章节起始偏移），用于进度换算
internal fun readerLocalCharPos(
    book: BookEntity?,
    chapters: List<ReaderChapter>,
    currentChapter: Int,
    pages: List<Paginator.Page>,
    page: Int
): Int {
    if ((book?.type ?: 1) != 0) return -1
    val ch = chapters.getOrNull(currentChapter) ?: return -1
    if (ch.start < 0) return -1
    val p = pages.getOrNull(page) ?: return ch.start
    return ch.start + p.start
}
