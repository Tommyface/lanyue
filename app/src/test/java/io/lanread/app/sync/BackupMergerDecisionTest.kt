package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2-1：把用户裁决接进合并器的场景测试。
 *
 * 三条硬约束：
 * 1. 有有效裁决的分歧**不再上报**，但要在 `resolvedConflicts` 里留痕；
 * 2. 裁决只影响取值，不影响并集 —— 书和书源的数量与默认规则下完全一致；
 * 3. 裁决过期（两端值变了）必须重新上报，绝不能用旧选择覆盖新数据。
 */
class BackupMergerDecisionTest {

    // ---------- 书名裁决 ----------

    @Test
    fun `保留云端书名时进度仍按较新的一方`() {
        // 本地进度新、云端名字新：用户选云端名字，不能把本地第 5 章回退到云端第 2 章
        val local = data(books = listOf(book(1, "本地名", chapter = 5, lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", chapter = 2, lastReadAt = 200)))

        val (merged, stats) = BackupMerger.merge(local, remote, decisions(bookDecision("本地名", "云端名", ConflictChoice.KEEP_REMOTE)))

        val book = merged.books.single()
        assertEquals("云端名", book.title)
        assertEquals(5, book.chapterIndex)
        assertEquals(0, stats.conflicts.size)
        assertEquals(1, stats.resolvedConflicts)
    }

    @Test
    fun `保留本地书名时不被进度较新的云端名字覆盖`() {
        val local = data(books = listOf(book(1, "本地名", chapter = 2, lastReadAt = 100)))
        val remote = data(books = listOf(book(9, "云端名", chapter = 8, lastReadAt = 900)))

        val (merged, stats) = BackupMerger.merge(local, remote, decisions(bookDecision("本地名", "云端名", ConflictChoice.KEEP_LOCAL)))

        assertEquals("本地名", merged.books.single().title)
        // 进度仍然取较新的云端，说明书名与进度确实解耦
        assertEquals(8, merged.books.single().chapterIndex)
        assertEquals(1, stats.resolvedConflicts)
    }

    @Test
    fun `没有裁决时照旧上报冲突`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 200)))

        val (_, stats) = BackupMerger.merge(local, remote)

        assertEquals(1, stats.conflicts.size)
        assertEquals(1, stats.conflictDetails.size)
        assertEquals(0, stats.resolvedConflicts)
    }

    @Test
    fun `裁决过期时重新上报冲突`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 200)))
        // 指纹对应的是「本地名 / 旧云端名」，与当前云端名不一致
        val stale = bookDecision("本地名", "旧云端名", ConflictChoice.KEEP_REMOTE)

        val (merged, stats) = BackupMerger.merge(local, remote, decisions(stale))

        assertEquals(1, stats.conflicts.size)
        assertEquals(0, stats.resolvedConflicts)
        // 未生效的裁决不能干预取值：仍按默认规则取进度较新一方的名字
        assertEquals("本地名", merged.books.single().title)
    }

    @Test
    fun `裁决不改变书籍数量与本地 id`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 200)))

        val (merged, _) = BackupMerger.merge(local, remote, decisions(bookDecision("本地名", "云端名", ConflictChoice.KEEP_REMOTE)))

        assertEquals(1, merged.books.size)
        assertEquals(1L, merged.books.single().id)
    }

    // ---------- 书源裁决 ----------

    @Test
    fun `保留云端书源时采用云端 json`() {
        val local = data(sources = listOf(source(1, """{"rule":"local"}""")))
        val remote = data(sources = listOf(source(9, """{"rule":"remote"}""")))

        val (merged, stats) = BackupMerger.merge(
            local,
            remote,
            decisions(sourceDecision("""{"rule":"local"}""", """{"rule":"remote"}""", ConflictChoice.KEEP_REMOTE)),
        )

        assertEquals("""{"rule":"remote"}""", merged.sources.single().json)
        assertEquals(1L, merged.sources.single().id)
        assertEquals(1, stats.resolvedConflicts)
        assertEquals(0, stats.conflicts.size)
    }

    @Test
    fun `书源裁决过期时重新上报`() {
        val local = data(sources = listOf(source(1, """{"rule":"local"}""")))
        val remote = data(sources = listOf(source(9, """{"rule":"remote"}""")))

        val (merged, stats) = BackupMerger.merge(
            local,
            remote,
            decisions(sourceDecision("""{"rule":"local"}""", """{"rule":"更早的云端"}""", ConflictChoice.KEEP_REMOTE)),
        )

        assertEquals(1, stats.conflicts.size)
        assertEquals(0, stats.resolvedConflicts)
        // 默认规则：书源以本地为准
        assertEquals("""{"rule":"local"}""", merged.sources.single().json)
    }

    // ---------- 拉取路径的钉回 ----------

    @Test
    fun `拉取时把已裁决保留本地的书名钉回`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 900)))

        val target = BackupMerger.applyPinnedLocal(
            local,
            remote,
            decisions(bookDecision("本地名", "云端名", ConflictChoice.KEEP_LOCAL)),
        )

        assertEquals("本地名", target.books.single().title)
        // 其余字段仍整库采用云端（进度、id 都跟着云端走），只钉住用户表态过的那一个字段
        assertEquals(9L, target.books.single().id)
        assertEquals(900L, target.books.single().lastReadAt)
    }

    @Test
    fun `保留云端的裁决不会在拉取时钉回本地`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 900)))

        val target = BackupMerger.applyPinnedLocal(
            local,
            remote,
            decisions(bookDecision("本地名", "云端名", ConflictChoice.KEEP_REMOTE)),
        )

        assertSame(remote, target)
    }

    @Test
    fun `没有裁决时拉取结果就是远端原样`() {
        val local = data(books = listOf(book(1, "本地名", lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "云端名", lastReadAt = 900)))

        val target = BackupMerger.applyPinnedLocal(local, remote, emptyMap())

        assertSame(remote, target)
    }

    @Test
    fun `拉取时把已裁决保留本地的书源 json 钉回`() {
        val local = data(sources = listOf(source(1, """{"rule":"local"}""")))
        val remote = data(sources = listOf(source(9, """{"rule":"remote"}""")))

        val target = BackupMerger.applyPinnedLocal(
            local,
            remote,
            decisions(sourceDecision("""{"rule":"local"}""", """{"rule":"remote"}""", ConflictChoice.KEEP_LOCAL)),
        )

        assertEquals("""{"rule":"local"}""", target.sources.single().json)
        assertNotEquals("""{"rule":"remote"}""", target.sources.single().json)
    }

    // ---------- fixtures ----------

    private fun decisions(vararg items: ConflictDecision): Map<String, ConflictDecision> =
        items.associateBy { it.key }

    private fun bookDecision(local: String, remote: String, choice: ConflictChoice) = ConflictDecision(
        key = SyncConflict.bookKey("1|http://book/书"),
        choice = choice,
        localFingerprint = local,
        remoteFingerprint = remote,
        decidedAt = 1L,
    )

    private fun sourceDecision(localBody: String, remoteBody: String, choice: ConflictChoice) = ConflictDecision(
        key = SyncConflict.sourceKey("http://source/a"),
        choice = choice,
        localFingerprint = ConflictFingerprint.sourceBody(localBody)!!,
        remoteFingerprint = ConflictFingerprint.sourceBody(remoteBody)!!,
        decidedAt = 1L,
    )

    private fun data(
        books: List<BookEntity> = emptyList(),
        sources: List<SourceEntity> = emptyList(),
    ) = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books,
        sources = sources,
    )

    private fun book(
        id: Long,
        title: String,
        chapter: Int = 0,
        lastReadAt: Long = 0,
    ) = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/书",
        chapterIndex = chapter,
        lastReadAt = lastReadAt,
        addedAt = 0,
    )

    private fun source(id: Long, body: String) = SourceEntity(
        id = id,
        name = "源A",
        url = "http://source/a",
        enabled = true,
        json = body,
    )
}
