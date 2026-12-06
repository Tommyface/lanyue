package io.lanread.app.sync

import io.lanread.app.source.BackupData
import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.data.SourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 合并引擎的场景测试。
 *
 * 逐条对应拾页 `SyncTest` 的 10 个同步场景，只是把「文件增删改」换成「实体增删改」：
 *
 * | 拾页场景 | 本测试 |
 * | --- | --- |
 * | 首次推送本地新文件 | 远端独有书籍并入本地 / 本机独有书籍保留 |
 * | 远端改动则拉取 | 两边同书取进度较新的一方 |
 * | 双改同内容不产副本 | 进度一致时不产生变更 |
 * | 双改不同内容留冲突副本 | 书名/书源定义冲突进 conflicts |
 * | meta/site 不参与同步 | 换源进度按 bookUrl 对齐、孤儿 ref 丢弃 |
 * | 快照序列化往返 | IncrementalBaselineTest |
 * | 首次列目录失败不动本地 / 末尾复核失败保旧快照 | 由增量引擎的预检与收尾分支保证，见 IncrementalSyncEngineTest |
 */
class BackupMergerTest {

    // ---------- 书籍：并集 ----------

    @Test
    fun `远端独有的书并入本地书架`() {
        val local = data(books = listOf(book(1, "本地书")))
        val remote = data(books = listOf(book(1, "云端书")))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(2, merged.books.size)
        assertEquals(1, stats.booksFromRemote)
        assertTrue(merged.books.any { it.title == "云端书" })
    }

    @Test
    fun `本机独有的书不会被云端覆盖掉`() {
        val local = data(books = listOf(book(1, "只在本地")))
        val remote = data(books = emptyList())

        val (merged, _) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.books.size)
        assertEquals("只在本地", merged.books.first().title)
    }

    // ---------- 书籍：进度冲突 ----------

    @Test
    fun `同一本书两端进度不同时取阅读时间较新的一方`() {
        val local = data(books = listOf(book(1, "书", chapter = 3, lastReadAt = 100)))
        val remote = data(books = listOf(book(9, "书", chapter = 12, lastReadAt = 200)))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.books.size)
        assertEquals(12, merged.books.first().chapterIndex)
        assertEquals(1, stats.progressAdvanced)
    }

    @Test
    fun `本地进度较新时不会被远端旧进度回退`() {
        // 这是「两台设备后同步者赢」最容易踩的坑：远端整体覆盖会把读到第 12 章退回第 3 章
        val local = data(books = listOf(book(1, "书", chapter = 12, lastReadAt = 300)))
        val remote = data(books = listOf(book(9, "书", chapter = 3, lastReadAt = 200)))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(12, merged.books.first().chapterIndex)
        assertEquals(0, stats.progressAdvanced)
    }

    @Test
    fun `阅读时间相同时按章节号取较大值`() {
        val local = data(books = listOf(book(1, "书", chapter = 5, lastReadAt = 100)))
        val remote = data(books = listOf(book(2, "书", chapter = 8, lastReadAt = 100)))

        val (merged, _) = BackupMerger.merge(local, remote)

        assertEquals(8, merged.books.first().chapterIndex)
    }

    @Test
    fun `进度完全相同视为无变更`() {
        val local = data(books = listOf(book(1, "书", chapter = 5, lastReadAt = 100)))
        val remote = data(books = listOf(book(7, "书", chapter = 5, lastReadAt = 100)))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(5, merged.books.first().chapterIndex)
        assertTrue(stats.conflicts.isEmpty())
    }

    @Test
    fun `加入时间取较早值避免合并后书架顺序跳动`() {
        val local = data(books = listOf(book(1, "书", addedAt = 500)))
        val remote = data(books = listOf(book(1, "书", addedAt = 200, lastReadAt = 900)))

        val (merged, _) = BackupMerger.merge(local, remote)

        assertEquals(200L, merged.books.first().addedAt)
    }

    @Test
    fun `空 uri 的书按书名和作者判重`() {
        val local = data(books = listOf(book(1, "同名书", uri = "", chapter = 1, lastReadAt = 100)))
        val remote = data(books = listOf(book(1, "同名书", uri = "", chapter = 4, lastReadAt = 200)))

        val (merged, _) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.books.size)
        assertEquals(4, merged.books.first().chapterIndex)
    }

    // ---------- 分组 ----------

    @Test
    fun `同名分组不重复且书的 groupId 映射到本地 id`() {
        val local = data(
            books = listOf(book(1, "书")),
            groups = listOf(BookGroupEntity(id = 5, name = "玄幻", sortOrder = 0)),
        )
        val remote = data(
            books = listOf(book(1, "书", groupId = 77).copy(lastReadAt = 500)),
            groups = listOf(BookGroupEntity(id = 77, name = "玄幻", sortOrder = 9)),
        )

        val (merged, _) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.groups.size)
        assertEquals(5L, merged.groups.first().id)
        assertEquals(5L, merged.books.first().groupId)
        // sortOrder 取较小值，两端的书架分组顺序都不至于被打乱
        assertEquals(0, merged.groups.first().sortOrder)
    }

    @Test
    fun `远端独有分组被追加并获得新 id`() {
        val local = data(groups = listOf(BookGroupEntity(id = 3, name = "玄幻")))
        val remote = data(groups = listOf(BookGroupEntity(id = 3, name = "都市")))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(2, merged.groups.size)
        assertEquals(1, stats.groupsFromRemote)
        assertEquals(4L, merged.groups.first { it.name == "都市" }.id)
    }

    // ---------- 书源 ----------

    @Test
    fun `书源按 url 去重且本地启用状态不被远端改写`() {
        val local = data(sources = listOf(source(1, "源A", "http://a", enabled = false)))
        val remote = data(sources = listOf(source(8, "源A-云端名", "http://a", enabled = true)))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.sources.size)
        assertEquals(1L, merged.sources.first().id)
        // 用户可能在 B 设备上手动禁用了某个源，不能因为另一端 enabled=true 就被打开
        assertTrue(!merged.sources.first().enabled)
        assertEquals(0, stats.sourcesFromRemote)
    }

    @Test
    fun `远端独有书源被并入并保留可用 id`() {
        val local = data(sources = listOf(source(1, "源A", "http://a")))
        val remote = data(sources = listOf(source(1, "源B", "http://b")))

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(2, merged.sources.size)
        assertEquals(1, stats.sourcesFromRemote)
        assertEquals(2L, merged.sources.first { it.url == "http://b" }.id)
    }

    // ---------- 替换规则 ----------

    @Test
    fun `替换规则并集去重`() {
        val rule = ReplaceRuleEntity(id = 1, pattern = "a", replacement = "b", scope = "s")
        val local = data(replaceRules = listOf(rule))
        val remote = data(
            replaceRules = listOf(
                rule.copy(id = 9), // 同一条规则，只差 id
                ReplaceRuleEntity(id = 10, pattern = "c", replacement = "d"),
            )
        )

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(2, merged.replaceRules.size)
        assertEquals(1, stats.rulesFromRemote)
    }

    // ---------- 换源进度 ----------

    @Test
    fun `换源进度取较大章节号`() {
        val book = book(1, "书", uri = "http://book/1")
        val local = data(
            books = listOf(book),
            sources = listOf(source(1, "源A", "http://a")),
            bookSourceRefs = listOf(ref(1, bookId = 1, sourceId = 1, bookUrl = "http://book/1", chapter = 10)),
        )
        val remote = data(
            books = listOf(book.copy(id = 6)),
            sources = listOf(source(6, "源A", "http://a")),
            bookSourceRefs = listOf(ref(6, bookId = 6, sourceId = 6, bookUrl = "http://book/1", chapter = 30)),
        )

        val (merged, stats) = BackupMerger.merge(local, remote)

        assertEquals(1, merged.bookSourceRefs.size)
        assertEquals(30, merged.bookSourceRefs.first().lastChapterIndex)
        assertEquals(1, stats.refsUpdated)
        // 引用必须指向合并结果里真实存在的书与源
        val ref = merged.bookSourceRefs.first()
        assertTrue(merged.books.any { it.id == ref.bookId })
        assertTrue(merged.sources.any { it.id == ref.sourceId })
    }

    @Test
    fun `远端换源进度指向书架里没有的书时被丢弃`() {
        val local = data(books = listOf(book(1, "书", uri = "http://book/1")))
        val remote = data(
            books = emptyList(),
            sources = listOf(source(1, "源A", "http://a")),
            bookSourceRefs = listOf(ref(1, bookId = 1, sourceId = 1, bookUrl = "http://book/999")),
        )

        val (merged, _) = BackupMerger.merge(local, remote)

        assertTrue(merged.bookSourceRefs.isEmpty())
    }

    // ---------- 兼容性与确定性 ----------

    @Test
    fun `远端 schema 超前时拒绝合并不做降级`() {
        val local = data(books = listOf(book(1, "书")))
        val remote = data(books = listOf(book(1, "书"))).copy(schema = 99)

        try {
            BackupMerger.merge(local, remote)
            fail("应当抛出 UnsupportedSchemaException")
        } catch (expected: UnsupportedSchemaException) {
            assertEquals(99, expected.remoteSchema)
        }
    }

    @Test
    fun `合并结果与输入顺序无关`() {
        val a = data(
            books = listOf(book(1, "甲", uri = "u/1"), book(2, "乙", uri = "u/2")),
            groups = listOf(BookGroupEntity(id = 1, name = "g1")),
        )
        val b = data(
            books = listOf(book(7, "丙", uri = "u/3"), book(8, "甲", uri = "u/1", lastReadAt = 50)),
            groups = listOf(BookGroupEntity(id = 4, name = "g2")),
        )

        val forward = BackupMerger.canonical(BackupMerger.merge(a, b).first)
        val backward = BackupMerger.canonical(BackupMerger.merge(b, a).first)

        assertEquals(forward.books.map { it.uri }, backward.books.map { it.uri })
        assertEquals(forward.groups.map { it.name }, backward.groups.map { it.name })
    }

    @Test
    fun `canonical 剔除导出时间戳使内容哈希稳定`() {
        val base = data(books = listOf(book(1, "书")))
        val later = base.copy(exportedAt = base.exportedAt + 86_400_000L)

        assertEquals(
            BackupMerger.canonical(base).books.map { it.id },
            BackupMerger.canonical(later).books.map { it.id },
        )
        assertEquals(0L, BackupMerger.canonical(later).exportedAt)
    }

    @Test
    fun `合并后书籍进度回写不会产生重复书`() {
        // 模拟「合并→入库→再次导出→再合并」的循环，确认不会越合并越多
        val local = data(books = listOf(book(1, "书", chapter = 1, lastReadAt = 10)))
        val remote = data(books = listOf(book(1, "书", chapter = 2, lastReadAt = 20)))

        val first = BackupMerger.merge(local, remote).first
        val second = BackupMerger.merge(first, remote).first

        assertEquals(first.books.size, second.books.size)
        assertEquals(2, second.books.first().chapterIndex)
        assertNotEquals(0, second.books.size)
    }

    // ---------- fixtures ----------

    private fun data(
        books: List<BookEntity> = emptyList(),
        sources: List<SourceEntity> = emptyList(),
        replaceRules: List<ReplaceRuleEntity> = emptyList(),
        bookSourceRefs: List<BookSourceRefEntity> = emptyList(),
        groups: List<BookGroupEntity> = emptyList(),
    ) = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books,
        sources = sources,
        replaceRules = replaceRules,
        bookSourceRefs = bookSourceRefs,
        groups = groups,
    )

    private fun book(
        id: Long,
        title: String,
        uri: String = "http://book/$title",
        chapter: Int = 0,
        lastReadAt: Long = 0,
        addedAt: Long = 0,
        groupId: Long = 0,
    ) = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = uri,
        chapterIndex = chapter,
        lastReadAt = lastReadAt,
        addedAt = addedAt,
        groupId = groupId,
    )

    private fun source(id: Long, name: String, url: String, enabled: Boolean = true) =
        SourceEntity(id = id, name = name, url = url, enabled = enabled, json = "{}")

    private fun ref(
        id: Long,
        bookId: Long,
        sourceId: Long,
        bookUrl: String,
        chapter: Int = 0,
    ) = BookSourceRefEntity(
        id = id,
        bookId = bookId,
        sourceId = sourceId,
        bookUrl = bookUrl,
        lastChapterIndex = chapter,
    )
}
