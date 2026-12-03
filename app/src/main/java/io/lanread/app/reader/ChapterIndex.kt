package io.lanread.app.reader

/**
 * Chapter index for local books (TXT / normalized EPUB).
 *
 * Pure JVM: no Android imports. Chapter titles are detected from standalone
 * heading lines. Detected offsets are character offsets into the decoded
 * whole-book text, so a chapter's content is text.substring(start, end).
 *
 * Zero user-facing strings here: this module holds no UI literals.
 */
object ChapterIndexScanner {

    /** One chapter: [start, end) character offsets into the whole book text. */
    data class Entry(val idx: Int, val title: String, val start: Int, val end: Int)

    // Heading patterns built from unicode escapes (CJK title conventions):
    // 1) CJK ordinal headings, e.g. the common Chinese novel chapter marker:
    //    \u7b2c (ordinal prefix) + short counter + \u7ae0/\u8282/\u5377/\u56de/\u90e8/\u96c6
    // 2) Latin headings: "Chapter 12 ..." / "CHAPTER I ..."
    private val CJK_HEADING = Regex(
        "^\\s*(\\u7b2c[0-9\\u4e00-\\u9fa5]{1,12}\\s*[\\u7ae0\\u8282\\u5377\\u56de\\u90e8\\u96c6][^\\n]{0,40})\\s*$"
    )
    private val LATIN_HEADING = Regex(
        "^\\s*(chapter\\s+[0-9ivxlcIVXLC]{1,7}[^\\n]{0,40})\\s*$",
        RegexOption.IGNORE_CASE
    )

    private const val MAX_HEADING_LEN = 50
    private const val MIN_CHAPTERS = 2

    /**
     * Scan the whole book text for standalone heading lines.
     * Returns at least one entry: when no headings are detected the whole
     * text is a single chapter with an empty title.
     */
    fun scan(text: String): List<Entry> {
        if (text.isEmpty()) return listOf(Entry(0, "", 0, 0))
        val hits = ArrayList<Triple<Int, Int, String>>() // start offset, end of line, title
        var lineStart = 0
        val n = text.length
        while (lineStart < n) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl == -1) n else nl
            val raw = text.substring(lineStart, lineEnd)
            if (raw.length <= MAX_HEADING_LEN) {
                val t = raw.trim()
                if (t.isNotEmpty() && !t.endsWith(".") && !t.endsWith("\uff0e")) {
                    val m = CJK_HEADING.matchEntire(raw) ?: LATIN_HEADING.matchEntire(raw)
                    if (m != null) {
                        hits.add(Triple(lineStart, if (nl == -1) n else nl + 1, t))
                    }
                }
            }
            lineStart = if (nl == -1) n else nl + 1
        }
        if (hits.size < MIN_CHAPTERS) {
            return listOf(Entry(0, "", 0, n))
        }
        val out = ArrayList<Entry>(hits.size + 1)
        // Any text before the first heading becomes a preface chapter.
        if (hits[0].first > 0 && text.substring(0, hits[0].first).trim().isNotEmpty()) {
            out.add(Entry(0, "", 0, hits[0].first))
        }
        for ((i, h) in hits.withIndex()) {
            // Chapter content starts at its own heading line.
            val start = h.first
            val end = if (i + 1 < hits.size) hits[i + 1].first else n
            out.add(Entry(out.size, h.third, start, end))
        }
        return out
    }
}

/**
 * Progress conversion for lazily indexed books: locate the chapter that
 * contains a global character position saved by the old unified pagination.
 */
object ChapterProgress {

    /** Index of the chapter containing [pos]; -1 when [chapters] is empty. */
    fun locate(chapters: List<ChapterIndexScanner.Entry>, pos: Int): Int {
        if (chapters.isEmpty()) return -1
        var found = 0
        for (c in chapters) {
            if (pos >= c.start) found = c.idx else break
        }
        return found
    }
}

/** Unified chapter list item shared by local and online reading paths. */
data class ReaderChapter(
    val index: Int,
    val title: String,
    /** Online: content URL. Local: empty string. */
    val url: String,
    /** Local only: [start, end) offsets into the whole decoded text; -1 when the chapter is stored as a standalone file. */
    val start: Int = -1,
    val end: Int = -1
)
