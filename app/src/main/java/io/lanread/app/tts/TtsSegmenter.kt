package io.lanread.app.tts

/**
 * Pure-JVM TTS text segmenter: splits chapter/page text into utterance-sized chunks.
 *
 * Rules:
 * - Sentence terminators: CJK sentence marks (full stop, exclamation, question, semicolon,
 *   ellipsis char) and newlines end a sentence.
 * - Short sentences are merged while the running buffer stays under [maxLen].
 * - A single sentence longer than [maxLen] is hard-split into [maxLen]-sized pieces.
 * - Blank segments are dropped.
 */
object TtsSegmenter {

    /** Hard upper bound per utterance (chars); conservative for engine limits (~4000 bytes). */
    const val DEFAULT_MAX = 300

    private val terminators = setOf(
        '\u3002', '\uFF01', '\uFF1F', '\uFF1B', '\u2026', '\n', '\r', '!', '?', ';'
    )

    fun split(text: String, maxLen: Int = DEFAULT_MAX): List<String> {
        if (text.isBlank()) return emptyList()
        // paragraphs are hard boundaries: sentences merge only within one paragraph
        val out = ArrayList<String>()
        val para = StringBuilder()
        val sentences = ArrayList<String>()
        fun flushSentence() {
            if (para.isNotEmpty()) {
                sentences.add(para.toString())
                para.setLength(0)
            }
        }
        fun flushPara() {
            flushSentence()
            if (sentences.isEmpty()) return
            val merged = ArrayList<String>()
            val merge = StringBuilder()
            for (s in sentences) {
                if (merge.isNotEmpty() && merge.length + s.length > maxLen) {
                    merged.add(merge.toString())
                    merge.setLength(0)
                }
                merge.append(s)
                if (merge.length >= maxLen) {
                    merged.add(merge.toString())
                    merge.setLength(0)
                }
            }
            if (merge.isNotEmpty()) merged.add(merge.toString())
            sentences.clear()
            out.addAll(merged.filter { it.isNotBlank() })
        }
        for (ch in text) {
            para.append(ch)
            if (ch == '\n' || ch == '\r') {
                flushPara()
            } else if (ch in terminators || para.length >= maxLen) {
                flushSentence()
            }
        }
        flushPara()
        return out
    }
}
