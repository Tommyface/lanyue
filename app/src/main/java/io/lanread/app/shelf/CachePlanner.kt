package io.lanread.app.shelf

/**
 * Pure-JVM cache scheduling: which chapter indexes should be fetched for a book,
 * given reading position, cache-ahead setting and what is already cached.
 */

const val MIN_CACHE_AHEAD = 1
const val MAX_CACHE_AHEAD = 20
const val DEFAULT_CACHE_AHEAD = 5

/** Clamp user setting into the supported range. */
fun clampCacheAhead(v: Int): Int = v.coerceIn(MIN_CACHE_AHEAD, MAX_CACHE_AHEAD)

/**
 * Chapters to prefetch: the N indexes right after currentIndex that are not
 * cached yet, in ascending order, bounded by the TOC size.
 */
fun planPrefetch(currentIndex: Int, totalChapters: Int, ahead: Int, cached: Set<Int>): List<Int> {
    if (totalChapters <= 0) return emptyList()
    val n = clampCacheAhead(ahead)
    val start = (currentIndex + 1).coerceAtLeast(0)
    val end = (start + n - 1).coerceAtMost(totalChapters - 1)
    if (start > end) return emptyList()
    return (start..end).filter { it !in cached }
}

/** Batch-cache plan for a shelf book: fetch from current position forward. */
fun planBookCache(currentChapterIndex: Int, totalChapters: Int, ahead: Int, cached: Set<Int>): List<Int> =
    planPrefetch(currentChapterIndex, totalChapters, ahead, cached)

/** Persistence cache file key for one chapter of one book. */
fun cacheKey(bookId: Long, chapterIndex: Int): String = "$bookId-$chapterIndex"
