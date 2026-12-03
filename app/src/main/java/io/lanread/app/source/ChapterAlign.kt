package io.lanread.app.source

/**
 * Chapter progress alignment across sources (used by the switch-source flow).
 * Strategy: exact title match -> normalized title match (strip whitespace/punct,
 * common chapter-number prefixes) -> index fallback clamped to target size -> 0.
 */
object ChapterAlign {

    fun normalizeTitle(t: String): String {
        var s = t.trim()
        // strip common decorative prefixes like "第x章"/"Chapter x" labels and numbering
        s = s.replace(Regex("""(?i)^(第\s*[0-9一二三四五六七八九十百千零两]+\s*[章节回话卷][\s::·、.]*)"""), "")
        s = s.replace(Regex("""(?i)^chapter\s*\d+\s*[:.\-]?\s*"""), "")
        // drop non-CJK/alnum decoration and unify width variants
        val sb = StringBuilder()
        for (c in s) {
            if (c.isWhitespace() || c == '·' || c == ':' || c == '：' || c == '-' || c == '—' ||
                c == '_' || c == '　' || c == '.' || c == '。'
            ) continue
            sb.append(c)
        }
        return sb.toString()
    }

    fun align(currentIndex: Int, currentTitle: String, targetTitles: List<String>): Int {
        if (targetTitles.isEmpty()) return 0
        val cur = currentTitle.trim()
        if (cur.isNotEmpty()) {
            val exact = targetTitles.indexOfFirst { it.trim() == cur }
            if (exact >= 0) return exact
            val curN = normalizeTitle(cur)
            if (curN.isNotEmpty()) {
                val norm = targetTitles.indexOfFirst { normalizeTitle(it) == curN }
                if (norm >= 0) return norm
            }
        }
        if (currentIndex in targetTitles.indices) return currentIndex
        return 0
    }
}
