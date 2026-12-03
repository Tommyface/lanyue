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
        file(context, bookId, chapterIndex).takeIf { it.isFile }?.readText()
    }.getOrNull()

    fun write(context: Context, bookId: Long, chapterIndex: Int, content: String) {
        if (content.isBlank()) return
        runCatching {
            file(context, bookId, chapterIndex).writeText(content)
        }
    }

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
