package io.lanread.app.reader

import kotlin.math.floor

/**
 * v0.4.64：页面行预算（纯逻辑，无 Android 依赖，可单测）。
 *
 * 分页与渲染必须使用同一行高：渲染端 Compose 固定 lineHeight = fontSize * lineSpacing，
 * 因此每行实际占用高度就是 lineHeight 像素，页面可容纳行数 = floor(可用高度 / lineHeight)。
 * 旧实现用 StaticLayout 的字体度量 * 行距倍数累加高度，单行高度比渲染端大 15%~20%，
 * 导致每页少排 2~3 行、页面底部留白（"文字没排满"）。
 */
object PageBudget {

    /** 单行像素高度：与 TextStyle.lineHeight = fontSize * lineSpacing 完全一致 */
    fun lineHeightPx(textSizePx: Float, lineSpacingMult: Float): Float =
        (textSizePx * lineSpacingMult).coerceAtLeast(1f)

    /** 一页最多可容纳的整行数（至少 1 行，避免高度异常时死循环） */
    fun linesPerPage(heightPx: Int, lineHeightPx: Float): Int {
        if (heightPx <= 0 || lineHeightPx <= 0f) return 1
        return floor(heightPx / lineHeightPx).toInt().coerceAtLeast(1)
    }
}
