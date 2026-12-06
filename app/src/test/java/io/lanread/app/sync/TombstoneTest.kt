package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 墓碑模型、集合运算、编解码与裁剪规则的纯 JVM 测试。
 *
 * 这一层不碰同步引擎，守的是「删除的判定口径」本身 ——
 * 口径错了，上面跑得再顺也会把不该删的书删掉：
 *
 * - `deletedAt` 取最大：两台设备都删过，保留更晚的那次；
 * - `addedAt <= deletedAt` 才算删：删掉又重新加回来的书不能被老墓碑压住；
 * - 脏墓碑必须丢掉：`deletedAt = 0` 会把所有历史书籍（`addedAt = 0`）一起压掉；
 * - 分片字节必须稳定：否则每轮同步都白传一片。
 */
class TombstoneTest {

    // ---------- 集合运算 ----------

    @Test
    fun `同一实体取更晚的删除时间`() {
        val earlier = TombstoneSet.of(listOf(book("a", deletedAt = 100)))
        val later = TombstoneSet.of(listOf(book("a", deletedAt = 300)))

        val merged = earlier.merge(later)

        assertEquals(1, merged.size)
        assertEquals(300L, merged.deletedAtOf(TombstoneKind.BOOK, key("a")))
    }

    @Test
    fun `合并结果与先后顺序无关`() {
        val a = TombstoneSet.of(listOf(book("a", 100), source("http://s", 200)))
        val b = TombstoneSet.of(listOf(book("a", 300), book("b", 50)))

        assertEquals(a.merge(b), b.merge(a))
        assertEquals(3, a.merge(b).size)
    }

    @Test
    fun `不同 kind 的同名键不会互相覆盖`() {
        val set = TombstoneSet.of(
            listOf(
                Tombstone(TombstoneKind.BOOK, "1|http://x", 100),
                Tombstone(TombstoneKind.SOURCE, "1|http://x", 100),
            ),
        )
        assertEquals(2, set.size)
    }

    // ---------- 压制判定 ----------

    @Test
    fun `删除时间晚于加入时间时压制`() {
        val set = TombstoneSet.of(listOf(book("a", deletedAt = 100)))
        assertTrue(set.suppresses(TombstoneKind.BOOK, key("a"), resurrectedAt = 0))
        assertTrue(set.suppresses(TombstoneKind.BOOK, key("a"), resurrectedAt = 100))
    }

    @Test
    fun `删掉又重新加入的书不被压制`() {
        val set = TombstoneSet.of(listOf(book("a", deletedAt = 100)))
        assertFalse(set.suppresses(TombstoneKind.BOOK, key("a"), resurrectedAt = 101))
    }

    @Test
    fun `没有墓碑的实体从不被压制`() {
        val set = TombstoneSet.of(listOf(book("a", deletedAt = 100)))
        assertFalse(set.suppresses(TombstoneKind.BOOK, key("b"), resurrectedAt = 0))
    }

    // ---------- 过期与容量 ----------

    @Test
    fun `超过书籍 TTL 的墓碑被丢掉`() {
        val now = 1_000_000_000_000L
        val fresh = book("fresh", deletedAt = now - 10)
        val stale = book("stale", deletedAt = now - TombstonePolicy.TTL_MILLIS - 1)

        val pruned = TombstoneSet.of(listOf(fresh, stale)).prune(now)

        assertEquals(1, pruned.size)
        assertNotNull(pruned.tombstoneOf(TombstoneKind.BOOK, key("fresh")))
        assertNull(pruned.tombstoneOf(TombstoneKind.BOOK, key("stale")))
    }

    @Test
    fun `书源用更短的 TTL`() {
        val now = 1_000_000_000_000L
        val url = "http://source/1"
        // 介于两个 TTL 之间：书该留、书源该丢
        val gap = TombstonePolicy.SOURCE_TTL_MILLIS + 1

        val pruned = TombstoneSet.of(
            listOf(
                book("a", deletedAt = now - gap),
                source(url, deletedAt = now - gap),
            ),
        ).prune(now)

        assertEquals(1, pruned.size)
        assertNotNull(pruned.tombstoneOf(TombstoneKind.BOOK, key("a")))
    }

    @Test
    fun `来自未来的墓碑不会被当成过期`() {
        val now = 1_000L
        val future = book("a", deletedAt = now + 86_400_000L)

        assertEquals(1, TombstoneSet.of(listOf(future)).prune(now).size)
    }

    @Test
    fun `超出容量时保留最新的条目`() {
        val entries = (1..5).map { book("b$it", deletedAt = it.toLong()) }

        val pruned = TombstoneSet.of(entries).prune(now = 100, maxEntries = 3)

        assertEquals(3, pruned.size)
        assertNotNull(pruned.tombstoneOf(TombstoneKind.BOOK, key("b5")))
        assertNull(pruned.tombstoneOf(TombstoneKind.BOOK, key("b1")))
    }

    // ---------- 脏数据 ----------

    @Test
    fun `零时间与空键的墓碑被丢弃`() {
        val set = TombstoneSet.of(
            listOf(
                Tombstone(TombstoneKind.BOOK, key("a"), 0),
                Tombstone(TombstoneKind.BOOK, "   ", 100),
                Tombstone("unknown", key("b"), 100),
                book("ok", 100),
            ),
        )

        assertEquals(1, set.size)
        assertNotNull(set.tombstoneOf(TombstoneKind.BOOK, key("ok")))
    }

    @Test
    fun `空集合是单例语义的相等对象`() {
        assertEquals(TombstoneSet.EMPTY, TombstoneSet.of(emptyList()))
        assertTrue(TombstoneSet.EMPTY.merge(TombstoneSet.EMPTY).isEmpty)
    }

    // ---------- 编解码 ----------

    @Test
    fun `编解码往返不丢字段`() {
        val set = TombstoneSet.of(
            listOf(
                book("a", 100).copy(device = "phone", label = "书A"),
                source("http://s", 200).copy(device = "pad", label = "源S"),
            ),
        )

        val decoded = TombstoneCodec.decode(TombstoneCodec.encode(TombstonesPart(items = set.items)))

        assertEquals(set, decoded)
    }

    @Test
    fun `同样内容产出逐字节相同的分片`() {
        val one = TombstoneSet.of(listOf(book("b", 200), book("a", 100), source("http://s", 150)))
        val two = TombstoneSet.of(listOf(source("http://s", 150), book("a", 100), book("b", 200)))

        assertTrue(
            TombstoneCodec.encode(TombstonesPart(items = one.items))
                .contentEquals(TombstoneCodec.encode(TombstonesPart(items = two.items))),
        )
    }

    @Test
    fun `外部 app 的墓碑分片被拒绝`() {
        val bytes = """{"app":"Other","items":[]}""".toByteArray()

        try {
            TombstoneCodec.decode(bytes)
            fail("应当拒绝非本应用的墓碑分片")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("不属于澜阅备份"))
        }
    }

    @Test
    fun `坏 JSON 抛格式异常而不是静默成功`() {
        try {
            TombstoneCodec.decode("{not json".toByteArray())
            fail("应当抛 SyncFormatException")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("无法解析"))
        }
    }

    // ---------- 裁剪 ----------

    @Test
    fun `按墓碑删掉书并清掉它的换源进度`() {
        val data = backup(
            books = listOf(bookEntity(1, "书A"), bookEntity(2, "书B")),
            refs = listOf(ref(bookUrl = "http://book/书A", chapter = 5), ref(bookUrl = "http://book/书B", chapter = 6)),
        )
        val set = TombstoneSet.of(listOf(TombstoneRules.bookTombstone(bookEntity(1, "书A"), 100)))

        val result = TombstonePruner.prune(data, set)

        assertEquals(listOf("书B"), result.data.books.map { it.title })
        assertEquals(1, result.removedBooks)
        assertEquals(1, result.removedRefs)
        assertEquals(1, result.removedEntities)
        assertTrue(result.changed)
    }

    @Test
    fun `按墓碑删掉书源`() {
        val data = backup(
            sources = listOf(SourceEntity(name = "源A", url = "http://s/a", json = "{}"),
                SourceEntity(name = "源B", url = "http://s/b", json = "{}"),),
        )
        val set = TombstoneSet.of(listOf(TombstoneRules.sourceTombstone("http://s/a", "源A", 100)))

        val result = TombstonePruner.prune(data, set)

        assertEquals(listOf("http://s/b"), result.data.sources.map { it.url })
        assertEquals(1, result.removedSources)
    }

    @Test
    fun `重新加入的书不会被裁剪`() {
        val old = bookEntity(1, "书A").copy(addedAt = 50)
        val revived = bookEntity(1, "书A").copy(addedAt = 500)
        val set = TombstoneSet.of(listOf(TombstoneRules.bookTombstone(old, 100)))

        assertTrue(TombstonePruner.prune(backup(books = listOf(old)), set).changed)
        assertFalse(TombstonePruner.prune(backup(books = listOf(revived)), set).changed)
    }

    @Test
    fun `没有墓碑时裁剪完全不动数据`() {
        val data = backup(books = listOf(bookEntity(1, "书A")))

        val result = TombstonePruner.prune(data, TombstoneSet.EMPTY)

        assertFalse(result.changed)
        assertEquals(data, result.data)
    }

    // ---------- 差分 ----------

    @Test
    fun `基线里有而本地没有的书产出墓碑`() {
        val deleted = TombstoneDiff.detectBooks(
            previousKeys = listOf(key("a"), key("b"), key("c")),
            currentBooks = listOf(bookEntity(1, "b")),
            now = 100,
            device = "phone",
        )

        assertEquals(listOf(key("a"), key("c")), deleted.map { it.key })
        assertTrue(deleted.all { it.deletedAt == 100L && it.device == "phone" })
        assertTrue(deleted.all { it.label.isEmpty() })
    }

    @Test
    fun `上次没有记录时不产出墓碑`() {
        assertTrue(TombstoneDiff.detectBooks(emptyList(), emptyList(), 100).isEmpty())
        assertTrue(TombstoneDiff.detectSources(emptyList(), emptyList(), 100).isEmpty())
    }

    @Test
    fun `删除数量超过阈值时给出可展示的熔断原因`() {
        assertNull(TombstoneDiff.guardMessage(previousCount = 100, removedCount = 5))
        // 阈值 = max(20, 100/2) = 50
        val message = TombstoneDiff.guardMessage(previousCount = 100, removedCount = 51)
        assertNotNull(message)
        assertTrue(message!!.contains("已中止同步"))
        assertTrue(message.contains("51"))
    }

    @Test
    fun `小书架允许一次删掉一半以上`() {
        // 阈值下限 20：20 本书删 15 本是正常整理，不该被拦
        assertNull(TombstoneDiff.guardMessage(previousCount = 20, removedCount = 15))
    }

    // ---------- fixtures ----------

    /** 书键口径与生产代码一致：type|uri。 */
    private fun key(title: String): String = "1|http://book/$title"

    private fun book(title: String, deletedAt: Long): Tombstone =
        TombstoneRules.bookTombstone(bookEntity(1, title), deletedAt)

    private fun source(url: String, deletedAt: Long): Tombstone =
        TombstoneRules.sourceTombstone(url, "源", deletedAt)

    private fun bookEntity(id: Long, title: String): BookEntity = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        addedAt = 0,
    )

    private fun ref(bookUrl: String, chapter: Int): BookSourceRefEntity = BookSourceRefEntity(
        bookId = 1,
        sourceId = 1,
        bookUrl = bookUrl,
        lastChapterIndex = chapter,
    )

    private fun backup(
        books: List<BookEntity> = emptyList(),
        sources: List<SourceEntity> = emptyList(),
        refs: List<BookSourceRefEntity> = emptyList(),
    ): BackupData = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books,
        sources = sources,
        replaceRules = emptyList(),
        bookSourceRefs = refs,
        groups = emptyList(),
    )
}
