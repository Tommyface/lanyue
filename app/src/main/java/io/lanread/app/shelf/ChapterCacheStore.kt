package io.lanread.app.shelf

import android.content.Context
import java.io.File

/**
 * File-backed chapter content cache: filesDir/chapter_cache/{bookId}/{idx}.txt.
 * Prefetched chapters persist across sessions; the reader consults it before
 * hitting the network, and batch cache workers write here.
 */
object ChapterCacheStore {

    fun dir(context: Context, bookId: Long): File =
        File(File(context.applicationContext.filesDir, "chapter_cache"), bookId.toString())

    fun read(context: Context, bookId: Long, chapterIndex: Int): String? = runCatching {
        val f = file(context, bookId, chapterIndex)
        // v0.4.65：0 字节文件视为未缓存（旧版直接返回空串，阅读器以为命中而显示空白章）
        if (!f.isFile || f.length() <= 0L) null else f.readText().ifBlank { null }
    }.getOrNull()

    fun write(context: Context, bookId: Long, chapterIndex: Int, content: String) {
        if (content.isBlank()) return
        runCatching {
            val d = dir(context, bookId).apply { mkdirs() }
            val target = File(d, "$chapterIndex.txt")
            // v0.4.65：原子写——先写同目录临时文件再 rename。旧版直接 writeText，
            // 写到一半被系统杀/断电会留下半截文件，下次阅读把半章当整章显示。
            val tmp = File(d, "$chapterIndex.txt.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                // 某些文件系统 rename 到已存在目标会失败：删旧再改名，失败则退回直接写
                target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeText(content)
                    tmp.delete()
                }
            }
            pruneIfNeeded(d)
        }
    }

    /**
     * v0.4.65：容量上限——每本书最多保留 [MAX_FILES_PER_BOOK] 个章节文件，超了按最后修改时间删最旧。
     * 旧版无上限，连续阅读几百章 + 预取会无声吃掉几十 MB 私有存储。
     */
    private fun pruneIfNeeded(d: File) {
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".txt") } ?: return
        if (files.size <= MAX_FILES_PER_BOOK) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_FILES_PER_BOOK)
            .forEach { runCatching { it.delete() } }
    }

    private const val MAX_FILES_PER_BOOK = 400

    fun deleteBook(context: Context, bookId: Long) {
        runCatching { dir(context, bookId).deleteRecursively() }
    }

    fun cachedIndexes(context: Context, bookId: Long): Set<Int> = runCatching {
        dir(context, bookId).listFiles()
            ?.mapNotNull { f -> f.nameWithoutExtension.toIntOrNull() }
            ?.toSet()
    }.getOrNull() ?: emptySet()

    private fun file(context: Context, bookId: Long, chapterIndex: Int): File =
        File(dir(context, bookId).apply { mkdirs() }, "$chapterIndex.txt")
}
