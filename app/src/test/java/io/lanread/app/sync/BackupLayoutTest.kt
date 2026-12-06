package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 布局与清单的确定性测试。
 *
 * 「第二次同步 0 传输」完全依赖这一条：**同样的库必须产出逐字节相同的分片**。
 * 一旦 split 里混进时间戳、自增 id 或无序集合，哈希每轮都变，增量就退化成全量。
 */
class BackupLayoutTest {

    // ---------- 确定性 ----------

    @Test
    fun `同一份数据两次拆分产出相同字节`() {
        val data = sample()
        val a = BackupLayout.split(data)
        val b = BackupLayout.split(data.copy(exportedAt = data.exportedAt + 999_999))

        assertEquals(a.keys, b.keys)
        for (path in a.keys) {
            assertArrayEquals("$path 不应随时间戳变化", a.getValue(path), b.getValue(path))
        }
    }

    @Test
    fun `顺序不同的同一批书产出相同分片`() {
        val books = listOf(book(3, "丙"), book(1, "甲"), book(2, "乙"))
        val a = BackupLayout.split(data(books = books))
        val b = BackupLayout.split(data(books = books.reversed()))

        for (path in a.keys) {
            assertArrayEquals(path, a.getValue(path), b.getValue(path))
        }
    }

    @Test
    fun `本地自增 id 变化不影响分片内容`() {
        val books = listOf(book(1, "甲"), book(2, "乙"))
        val renumbered = listOf(book(101, "甲"), book(102, "乙"))

        val a = BackupLayout.hashes(BackupLayout.split(data(books = books)))
        val b = BackupLayout.hashes(BackupLayout.split(data(books = renumbered)))

        assertEquals(a, b)
    }

    // ---------- 拆分 / 回拼 ----------

    @Test
    fun `拆分再回拼不丢数据`() {
        val original = sample()
        val restored = BackupLayout.assemble(BackupLayout.split(original))

        assertEquals(original.books.map { it.uri }.sorted(), restored.books.map { it.uri }.sorted())
        assertEquals(original.groups.size, restored.groups.size)
        assertEquals(original.sources.size, restored.sources.size)
        assertEquals(original.replaceRules.size, restored.replaceRules.size)
        assertEquals(BackupLayout.APP_NAME, restored.app)
        // 分片不携带导出时间，回拼时归零，避免「读一次就变成本地变更」
        assertEquals(0L, restored.exportedAt)
    }

    @Test
    fun `书籍按 bookKey 哈希分片且不超过上限`() {
        val books = (1..500).map { book(it.toLong(), "书$it") }
        val parts = BackupLayout.split(data(books = books))

        val shards = parts.keys.filter { BackupLayout.isBookShard(it) }
        assertTrue("分片数不应超过设定上限", shards.size <= BackupLayout.BOOK_SHARDS)
        assertEquals(parts.keys.filter { it.startsWith("data/books/") }.size, shards.size)
    }

    @Test
    fun `空书架不产出书籍分片`() {
        val parts = BackupLayout.split(data(books = emptyList()))

        assertTrue(parts.keys.none { BackupLayout.isBookShard(it) })
        assertTrue(parts.containsKey(BackupLayout.GROUPS))
    }

    @Test
    fun `分片路径白名单只放行约定文件`() {
        assertTrue(BackupLayout.isManaged(BackupLayout.GROUPS))
        assertTrue(BackupLayout.isManaged(BackupLayout.bookShardPath(3)))
        assertTrue("L2-3 墓碑分片", BackupLayout.isManaged(BackupLayout.TOMBSTONES))
        assertFalse("清单自身不是分片", BackupLayout.isManaged(BackupLayout.MANIFEST))
        assertFalse("旧版整库文件不是分片", BackupLayout.isManaged(BackupLayout.LEGACY))
        assertFalse(BackupLayout.isManaged("data/books/../secret.json"))
        assertFalse(BackupLayout.isManaged("notes.txt"))
    }

    // ---------- 清单 ----------

    @Test
    fun `清单编解码往返一致且按路径排序`() {
        val manifest = BackupManifest(
            books = 2,
            generatedAt = 123L,
            files = listOf(
                BackupManifestFile(BackupLayout.SOURCES, "bb", 2),
                BackupManifestFile(BackupLayout.GROUPS, "aa", 1),
            ),
        )

        val decoded = BackupManifestCodec.decode(BackupManifestCodec.encode(manifest))

        assertEquals(listOf(BackupLayout.GROUPS, BackupLayout.SOURCES), decoded.files.map { it.path })
        assertEquals(2, decoded.books)
        assertEquals(manifest.hashes(), decoded.hashes())
    }

    @Test
    fun `清单格式版本超前时拒绝`() {
        val bad = """{"app":"LanRead","format":99,"schema":3,"books":0,"generatedAt":0,"files":[]}"""

        try {
            BackupManifestCodec.decode(bad.toByteArray())
            fail("更高 format 应拒绝")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("format"))
        }
    }

    @Test
    fun `清单数据 schema 超前时抛出可识别的异常`() {
        val bad = """{"app":"LanRead","format":2,"schema":99,"books":0,"generatedAt":0,"files":[]}"""

        try {
            BackupManifestCodec.decode(bad.toByteArray())
            fail("更高 schema 应拒绝")
        } catch (e: UnsupportedSchemaException) {
            assertEquals(99, e.remoteSchema)
            assertEquals(BackupMerger.SUPPORTED_SCHEMA, e.supported)
        }
    }

    @Test
    fun `清单不是澜阅备份时拒绝`() {
        val bad = """{"app":"OtherApp","format":2,"schema":3,"books":0,"generatedAt":0,"files":[]}"""

        try {
            BackupManifestCodec.decode(bad.toByteArray())
            fail("非澜阅备份应拒绝")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("澜阅"))
        }
    }

    @Test
    fun `清单里重复路径时拒绝`() {
        val bad = BackupManifest(
            files = listOf(
                BackupManifestFile(BackupLayout.GROUPS, "aa", 1),
                BackupManifestFile(BackupLayout.GROUPS, "bb", 2),
            ),
        )

        try {
            BackupManifestCodec.decode(BackupManifestCodec.encode(bad))
            fail("重复路径应拒绝")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("重复"))
        }
    }

    @Test
    fun `空清单内容视为格式错误`() {
        try {
            BackupManifestCodec.decode(ByteArray(0))
            fail("空内容应拒绝")
        } catch (e: SyncFormatException) {
            // 期望行为
        }
    }

    // ---------- L2-3：墓碑分片 ----------

    @Test
    fun `没有墓碑时不产出墓碑分片`() {
        val parts = BackupLayout.split(sample(), TombstoneSet.EMPTY)
        assertFalse(parts.containsKey(BackupLayout.TOMBSTONES))
    }

    @Test
    fun `墓碑随分片落盘并能回拼`() {
        val set = TombstoneSet.of(listOf(Tombstone(TombstoneKind.BOOK, "1|http://book/丁", 100)))

        val assembled = BackupLayout.assembleWith(BackupLayout.split(sample(), set))

        assertEquals(set, assembled.tombstones)
        assertEquals(listOf("甲", "乙", "丙"), assembled.data.books.map { it.title })
    }

    @Test
    fun `同一批墓碑两次拆分字节相同`() {
        val one = TombstoneSet.of(
            listOf(Tombstone(TombstoneKind.BOOK, "b", 2), Tombstone(TombstoneKind.SOURCE, "a", 1)),
        )
        val two = TombstoneSet.of(
            listOf(Tombstone(TombstoneKind.SOURCE, "a", 1), Tombstone(TombstoneKind.BOOK, "b", 2)),
        )

        assertArrayEquals(
            BackupLayout.split(sample(), one)[BackupLayout.TOMBSTONES],
            BackupLayout.split(sample(), two)[BackupLayout.TOMBSTONES],
        )
    }

    @Test
    fun `云端没有墓碑分片时按空墓碑处理`() {
        // 老客户端写的备份没有这一片，升级后第一次同步不能因此失败
        val assembled = BackupLayout.assembleWith(BackupLayout.split(sample()))
        assertTrue(assembled.tombstones.isEmpty)
    }

    // ---------- fixtures ----------

    private fun sample() = data(
        books = listOf(book(1, "甲"), book(2, "乙"), book(3, "丙")),
        groups = listOf(BookGroupEntity(id = 1, name = "默认", sortOrder = 0)),
        sources = listOf(SourceEntity(id = 1, name = "源", url = "http://s", enabled = true, json = "{}")),
    )

    private fun data(
        books: List<BookEntity> = emptyList(),
        groups: List<BookGroupEntity> = emptyList(),
        sources: List<SourceEntity> = emptyList(),
    ) = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books,
        groups = groups,
        sources = sources,
    )

    private fun book(id: Long, title: String) = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        addedAt = 0,
    )
}
