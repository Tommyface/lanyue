package io.lanread.app.reader

import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/**
 * 文本静态分页引擎：按段落贪心填充页面。
 * 段落布局基于 substring 构建（0 基偏移，无绝对/相对歧义），
 * 行末偏移换算为全文字符索引由调用处 segStart + rel 完成。
 *
 * v0.4.64 修复：分页按"整行预算"计算，行高与渲染端固定 lineHeight 同源
 * （见 [PageBudget]），不再用 StaticLayout.height（字体度量 * 行距倍数）累加，
 * 避免每页少排数行、页面底部大片留白（"文字没排满"）。
 * 换行位置使用 StaticLayout 的 lineCount / getLineEnd，与 Compose Paragraph
 * 同一套断行实现，且 paint 需带上与渲染端一致的 letterSpacing / typeface。
 */
object Paginator {

    data class Page(val start: Int, val end: Int)

    fun paginate(
        text: String,
        widthPx: Int,
        heightPx: Int,
        paint: TextPaint,
        lineSpacingMult: Float
    ): List<Page> {
        if (text.isEmpty()) return listOf(Page(0, 0))
        if (widthPx <= 0 || heightPx <= 0) return listOf(Page(0, text.length))
        val lineH = PageBudget.lineHeightPx(paint.textSize, lineSpacingMult)
        val maxLines = PageBudget.linesPerPage(heightPx, lineH)
        val pages = ArrayList<Page>()
        val n = text.length
        var pos = 0
        while (pos < n) {
            val pageStart = pos
            var linesUsed = 0
            var lastGood = pos
            var segStart = pos
            while (segStart < n && linesUsed < maxLines) {
                val nl = text.indexOf('\n', segStart)
                val segEnd = if (nl == -1) n else nl + 1
                // 去掉段尾换行再测量：否则 StaticLayout 会多算一个空行，页底出现假空行
                val measured = text.substring(segStart, segEnd).trimEnd('\n')
                val remain = maxLines - linesUsed
                if (measured.isEmpty()) {
                    // 纯空行占满 1 行
                    linesUsed += 1
                    lastGood = segEnd
                    segStart = segEnd
                    continue
                }
                val layout = buildLayout(measured, widthPx, paint)
                val need = layout.lineCount
                if (need <= remain) {
                    linesUsed += need
                    lastGood = segEnd
                    segStart = segEnd
                } else {
                    // 本段只放得下前 remain 行：getLineEnd 为相对 slice 起点（0 基）
                    lastGood = segStart + layout.getLineEnd(remain - 1)
                    break
                }
            }
            val pageEnd = if (lastGood > pageStart) lastGood else minOf(pageStart + 1, n)
            pages.add(Page(pageStart, pageEnd))
            pos = pageEnd
        }
        return pages
    }

    private fun buildLayout(text: String, widthPx: Int, paint: TextPaint): StaticLayout =
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPx)
            // 行距只由页面行预算控制：这里用 1.0 保证 lineCount 只反映断行，不掺行高
            .setLineSpacing(0f, 1f)
            .setIncludePad(false)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()

    fun pageOf(pages: List<Page>, charOffset: Int): Int {
        for ((i, p) in pages.withIndex()) {
            if (charOffset < p.end) return i
        }
        return (pages.size - 1).coerceAtLeast(0)
    }
}
