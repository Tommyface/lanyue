package io.lanread.app.source

/** 匹配度排序：完全匹配 > 前缀匹配 > 包含匹配 > 其他 */
internal fun sortHitsByMatch(
    hits: List<SourceRepository.SearchHit>,
    keyword: String
): List<SourceRepository.SearchHit> {
    val kw = keyword.trim()
    if (kw.isEmpty()) return hits
    return hits.sortedByDescending { hit ->
        when {
            hit.title == kw -> 4
            hit.title.startsWith(kw) -> 3
            hit.title.contains(kw) -> 2
            else -> 1
        }
    }
}
