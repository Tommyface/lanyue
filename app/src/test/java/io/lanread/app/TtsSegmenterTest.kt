package io.lanread.app

import io.lanread.app.tts.TtsSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsSegmenterTest {

    @Test
    fun `empty and blank inputs yield no chunks`() {
        assertTrue(TtsSegmenter.split("").isEmpty())
        assertTrue(TtsSegmenter.split("   \n  ").isEmpty())
    }

    @Test
    fun `merges sentences within a paragraph but keeps paragraphs separate`() {
        assertEquals(
            listOf("一。二。三。\n", "四。"),
            TtsSegmenter.split("一。二。三。\n四。")
        )
        // no paragraph break -> whole text merges into one chunk
        assertEquals(listOf("第一句。第二句！第三句？"), TtsSegmenter.split("第一句。第二句！第三句？"))
    }

    @Test
    fun `merges short sentences under max length`() {
        val text = "短一。短二。短三。"
        val out = TtsSegmenter.split(text, maxLen = 100)
        // all short -> merged into a single chunk
        assertEquals(1, out.size)
        assertEquals(text, out[0])
    }

    @Test
    fun `respects max length when merging`() {
        val a = "甲".repeat(20) + "。"
        val b = "乙".repeat(20) + "。"
        val c = "丙".repeat(20) + "。"
        val out = TtsSegmenter.split(a + b + c, maxLen = 45)
        // each is 21 chars; 21+21=42 fits, +21=63 exceeds -> two chunks
        assertEquals(2, out.size)
        assertEquals(a + b, out[0])
        assertEquals(c, out[1])
    }

    @Test
    fun `hard-splits a single overlong sentence`() {
        val long = "字".repeat(250)
        val out = TtsSegmenter.split(long, maxLen = 100)
        assertEquals(3, out.size)
        assertTrue(out.all { it.length <= 100 })
        assertEquals(long, out.joinToString(""))
    }

    @Test
    fun `newline ends a segment`() {
        val out = TtsSegmenter.split("段落一\n段落二")
        assertEquals(listOf("段落一\n", "段落二"), out)
    }

    @Test
    fun `round trip preserves text`() {
        val text = "你好。世界！再来一句？最后没有句号"
        val out = TtsSegmenter.split(text)
        assertEquals(text, out.joinToString(""))
    }
}
