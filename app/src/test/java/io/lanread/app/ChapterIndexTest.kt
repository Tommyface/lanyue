package io.lanread.app

import io.lanread.app.reader.ChapterIndexScanner
import io.lanread.app.reader.ChapterProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 5: chapter index building / lazy scan / progress conversion (pure JVM).
 * CJK literals are built from unicode escapes to keep this module ASCII-only.
 */
class ChapterIndexTest {

    private fun ch(char: String): String = String(Character.toChars(Integer.parseInt(char, 16)))

    // 第 / 章 / 节 / 卷
    private val di = ch("7b2c")
    private val zhang = ch("7ae0")
    private val jie = ch("8282")

    private fun heading(n: Int): String = "$di${n}$zhang Title $n"

    private fun book(vararg titles: String, bodyLen: Int = 40): String {
        val sb = StringBuilder()
        titles.forEachIndexed { i, t ->
            if (i > 0) sb.append("\n\n")
            sb.append(t).append("\n\n")
            repeat(bodyLen) { sb.append("body${i}x\n") }
        }
        return sb.toString()
    }

    @Test
    fun `cjk headings produce ordered entries with contiguous offsets`() {
        val text = book(heading(1), heading(2), heading(3))
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(3, entries.size)
        assertEquals(listOf(0, 1, 2), entries.map { it.idx })
        assertEquals(listOf(heading(1), heading(2), heading(3)), entries.map { it.title })
        // Offsets are contiguous: each chapter starts where the previous ended.
        assertEquals(entries.last().end, text.length)
        for (i in 1 until entries.size) {
            assertEquals(entries[i - 1].end, entries[i].start)
        }
        // Slice round-trips to the expected chapter content.
        val slice = text.substring(entries[1].start, entries[1].end)
        assertTrue(slice.startsWith(heading(2)))
        assertTrue(slice.contains("body1x"))
        assertTrue(!slice.contains("body0x"))
    }

    @Test
    fun `preface before first heading becomes its own chapter`() {
        val text = "preface text\n\n" + book(heading(1), heading(2))
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(3, entries.size)
        assertEquals("", entries[0].title)
        assertTrue(entries[0].start == 0)
        assertTrue(text.substring(entries[0].start, entries[0].end).contains("preface"))
        assertEquals(heading(1), entries[1].title)
    }

    @Test
    fun `latin chapter headings are detected`() {
        val text = book("Chapter 1", "Chapter 2")
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(2, entries.size)
        assertEquals("Chapter 1", entries[0].title)
    }

    @Test
    fun `section sub-headings are detected`() {
        val text = book("$di${10}$jie One", "$di${11}$jie Two")
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(2, entries.size)
    }

    @Test
    fun `no headings falls back to a single chapter`() {
        val text = "plain body line\nanother line\nno titles here"
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(1, entries.size)
        assertEquals(0, entries[0].start)
        assertEquals(text.length, entries[0].end)
        assertEquals("", entries[0].title)
    }

    @Test
    fun `single occurrence does not split the book`() {
        val text = "intro\n\n${heading(1)}\n\nlong body without more headings".let { it } + "\nmore body"
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(1, entries.size)
    }

    @Test
    fun `long lines are not treated as headings`() {
        val text = book(heading(1), heading(2))
        val longLine = heading(9) + " very long trailing sentence that pushes the line beyond the heading limit padding padding"
        val withLong = text + "\n\n" + longLine + "\n\n" + "tail body"
        val entries = ChapterIndexScanner.scan(withLong)
        assertEquals(2, entries.size)
    }

    @Test
    fun `empty text yields one empty chapter`() {
        val entries = ChapterIndexScanner.scan("")
        assertEquals(1, entries.size)
        assertEquals(0, entries[0].end)
    }

    @Test
    fun `locate finds chapter containing global position`() {
        val text = book(heading(1), heading(2), heading(3), bodyLen = 10)
        val entries = ChapterIndexScanner.scan(text)
        assertEquals(0, ChapterProgress.locate(entries, 0))
        assertEquals(0, ChapterProgress.locate(entries, entries[0].end - 1))
        assertEquals(1, ChapterProgress.locate(entries, entries[1].start))
        assertEquals(2, ChapterProgress.locate(entries, entries[2].start))
        assertEquals(2, ChapterProgress.locate(entries, text.length))
    }

    @Test
    fun `locate on single chapter is always zero`() {
        val entries = ChapterIndexScanner.scan("no headings at all")
        assertEquals(0, ChapterProgress.locate(entries, 999))
    }
}
