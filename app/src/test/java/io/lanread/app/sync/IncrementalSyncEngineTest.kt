package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 增量同步编排测试。
 *
 * 直接对应 L1-2 的两条验收标准：
 * 1. **连续两次同步，第二次传输 ≈ 0** —— `连续两次同步第二次零传输`；
 * 2. **两台设备交替同步不丢进度** —— `另一台设备改动后本机只下载变化分片` 与
 *    `两端同时改动时合并后互相可见`。
 *
 * 其余用例守的是「出错时宁可不动本地」的底线：远端半成品、清单与内容不一致、
 * 云端被清空、旧版文件迁移、412 冲突重试。
 */
class IncrementalSyncEngineTest {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    // ---------- 首次上传 / 零传输 ----------

    @Test
    fun `首次同步上传全部分片与清单`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()

        val outcome = engine(local, store).sync()

        assertEquals(SyncAction.CREATED, outcome.action)
        assertTrue(store.files.containsKey(BackupLayout.MANIFEST))
        assertTrue(store.files.containsKey(BackupLayout.GROUPS))
        assertTrue(store.files.containsKey(BackupLayout.SOURCES))
        // 除清单外的分片数应与结果自报一致
        assertEquals(outcome.totalFiles, store.files.size - 1)
        assertEquals(2, BackupLayout.assemble(partsOf(store)).books.size)
    }

    @Test
    fun `连续两次同步第二次零传输`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()

        store.writes.clear()
        store.deletes.clear()
        store.reads.clear()

        val second = engine.sync()

        assertEquals(SyncAction.NO_CHANGE, second.action)
        assertEquals(0, second.transferredFiles)
        assertTrue("第二次不应有任何写入", store.writes.isEmpty())
        assertTrue("第二次不应有任何删除", store.deletes.isEmpty())
        assertEquals("第二次只应读清单", listOf(BackupLayout.MANIFEST), store.reads)
    }

    // ---------- 单边改动 ----------

    @Test
    fun `只有本地改动时只上传变化的分片`() = runBlocking {
        val books = (1..200).map { book(it.toLong(), "书$it") }
        val local = FakeLocal(data(books))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()

        store.writes.clear()
        local.text = encode(data(books.map { if (it.title == "书7") it.copy(chapterIndex = 9, lastReadAt = 99) else it }))

        val outcome = engine.sync()

        assertEquals(SyncAction.UPLOADED, outcome.action)
        assertEquals("改一本书只应重传一片", 1, outcome.uploadedFiles)
        assertEquals(0, outcome.downloadedFiles)
        assertFalse(outcome.localApplied)
        // 清单必然重写，加上那一片
        assertEquals(2, store.writes.size)
    }

    @Test
    fun `另一台设备改动后本机只下载变化分片`() = runBlocking {
        val books = (1..200).map { book(it.toLong(), "书$it") }
        val store = FakeStore()

        // 设备 A（手机）：首传并建立基线
        val phone = FakeLocal(data(books))
        val phoneEngine = engine(phone, store)
        phoneEngine.sync()

        // 设备 B（平板）：首次见到 v2 布局，全量对齐后建立自己的基线
        val pad = FakeLocal(data(books))
        val padEngine = engine(pad, store)
        padEngine.sync()

        // A 继续读了第 7 本
        phone.text = encode(data(books.map { if (it.title == "书7") it.copy(chapterIndex = 33, lastReadAt = 999) else it }))
        val push = phoneEngine.sync()
        assertEquals(SyncAction.UPLOADED, push.action)

        store.writes.clear()
        store.deletes.clear()
        store.reads.clear()

        // B 同步：本地没变、远端变了一片
        val pull = padEngine.sync()

        assertEquals(SyncAction.PULLED, pull.action)
        assertEquals("只应下载那一片", 1, pull.downloadedFiles)
        assertEquals(0, pull.uploadedFiles)
        assertEquals(33, padData(pad).books.first { it.title == "书7" }.chapterIndex)
    }

    @Test
    fun `两端同时改动时合并后互相可见`() = runBlocking {
        val books = (1..50).map { book(it.toLong(), "书$it") }
        val store = FakeStore()

        val phone = FakeLocal(data(books))
        val phoneEngine = engine(phone, store)
        phoneEngine.sync()

        val pad = FakeLocal(data(books))
        val padEngine = engine(pad, store)
        padEngine.sync()

        // 两端各读不同的书，谁都没先同步
        phone.text = encode(data(books.map { if (it.title == "书7") it.copy(chapterIndex = 33, lastReadAt = 999) else it }))
        pad.text = encode(data(books.map { if (it.title == "书9") it.copy(chapterIndex = 44, lastReadAt = 888) else it }))

        phoneEngine.sync()
        val merged = padEngine.sync()

        assertEquals(SyncAction.MERGED, merged.action)
        val onPad = padData(pad).books
        assertEquals(33, onPad.first { it.title == "书7" }.chapterIndex)
        assertEquals(44, onPad.first { it.title == "书9" }.chapterIndex)

        // 手机再同步一次，平板的进度要回来
        phoneEngine.sync()
        assertEquals(44, padData(phone).books.first { it.title == "书9" }.chapterIndex)
    }

    // ---------- 异常与保护 ----------

    @Test
    fun `清单与分片内容不一致时中止且不动本地`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A")))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()
        val before = local.text
        val importsBefore = local.imports

        // 篡改一片内容，同时把清单里该片的哈希改成对不上的值
        store.files[BackupLayout.GROUPS] = """{"app":"LanRead","schema":3,"kind":"groups","items":[]}""".toByteArray()
        val manifest = BackupManifestCodec.decode(store.files.getValue(BackupLayout.MANIFEST))
        store.files[BackupLayout.MANIFEST] = BackupManifestCodec.encode(
            manifest.copy(
                files = manifest.files.map {
                    if (it.path == BackupLayout.GROUPS) it.copy(sha256 = "deadbeefdeadbeef") else it
                },
            ),
        )

        try {
            engine.sync()
            fail("应该因为内容与清单不一致而中止")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("不一致"))
        }
        assertEquals(before, local.text)
        assertEquals(importsBefore, local.imports)
    }

    @Test
    fun `云端被清空时熔断并且不覆盖本地`() = runBlocking {
        val books = (1..50).map { book(it.toLong(), "书$it") }
        val local = FakeLocal(data(books))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()
        val before = local.text

        // 模拟云端被换成空库（有人清空了书架并同步）
        store.files.clear()
        writeRemote(store, data())

        try {
            engine.sync()
            fail("云端书数骤减应触发熔断")
        } catch (e: WebDavException) {
            assertTrue(e.message!!.contains("中止同步"))
        }
        assertEquals(before, local.text)
        assertEquals(0, local.imports) // 熔断发生在 importText 之前，本地一次都没被覆盖
    }

    @Test
    fun `412 冲突后重试一轮即可完成`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A")))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()

        local.text = encode(data(book(1, "书A"), book(2, "书B")))
        // 第一次写清单时模拟「另一个设备刚好抢先」：返回 412 并换掉 ETag
        store.conflictsOnManifestWrite = 1

        val outcome = engine.sync()

        assertEquals(SyncAction.UPLOADED, outcome.action)
        assertEquals(0, store.conflictsOnManifestWrite)
        val remote = BackupLayout.assemble(partsOf(store))
        assertEquals(2, remote.books.size)
    }

    @Test
    fun `本地导出为空时拒绝上传`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A")))
        local.text = ""
        val store = FakeStore()

        try {
            engine(local, store).sync()
            fail("本地导出为空不应继续")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("本地导出为空"))
        }
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `远端分支被篡改成未知路径时拒绝`() = runBlocking {
        val local = FakeLocal(data(book(1, "书A")))
        val store = FakeStore()
        val engine = engine(local, store)
        engine.sync()

        val manifest = BackupManifestCodec.decode(store.files.getValue(BackupLayout.MANIFEST))
        store.files[BackupLayout.MANIFEST] = BackupManifestCodec.encode(
            manifest.copy(files = manifest.files + BackupManifestFile("evil/notes.txt", "aa", 1)),
        )

        try {
            engine.sync()
            fail("清单里的未知路径应被拒绝")
        } catch (e: SyncFormatException) {
            assertTrue(e.message!!.contains("未知文件"))
        }
    }

    // ---------- 旧版兼容 ----------

    @Test
    fun `旧版整库文件一次性导入并保留原文件`() = runBlocking {
        val store = FakeStore()
        // 云端只有老客户端写的 lanread-backup.json
        store.files[BackupLayout.LEGACY] = encode(data(book(9, "旧备份书"))).toByteArray()

        val local = FakeLocal(data(book(1, "本地书")))

        val outcome = engine(local, store).sync()

        assertEquals(SyncAction.MERGED, outcome.action)
        assertTrue("应写出 v2 布局的清单", store.files.containsKey(BackupLayout.MANIFEST))
        assertTrue("旧版文件必须保留，老客户端还要读", store.files.containsKey(BackupLayout.LEGACY))

        val remote = BackupLayout.assemble(partsOf(store))
        assertEquals(2, remote.books.size)
        assertEquals(2, padData(local).books.size)
    }

    @Test
    fun `旧版文件来自更高 schema 时拒绝迁移`() = runBlocking {
        val store = FakeStore()
        store.files[BackupLayout.LEGACY] =
            encode(data(book(9, "未来书")).copy(schema = 99)).toByteArray()

        try {
            engine(FakeLocal(data(book(1, "本地书"))), store).sync()
            fail("更高 schema 应拒绝")
        } catch (e: UnsupportedSchemaException) {
            assertEquals(99, e.remoteSchema)
        }
        assertFalse(store.files.containsKey(BackupLayout.MANIFEST))
    }

    // ---------- fixtures ----------

    private fun engine(
        local: LocalBackup,
        store: RemoteStore,
        baseline: IncrementalBaselineStore = FakeBaseline(),
    ) = IncrementalSyncEngine(
        local = local,
        store = store,
        baselineStore = baseline,
        json = json,
        clock = { 1_000L },
    )

    private fun data(
        vararg books: BookEntity,
        sources: List<SourceEntity> = emptyList(),
    ) = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books.toList(),
        sources = sources,
    )

    private fun data(books: List<BookEntity>): BackupData = data(*books.toTypedArray())

    private fun book(
        id: Long,
        title: String,
        chapter: Int = 0,
        lastReadAt: Long = 0,
    ) = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        chapterIndex = chapter,
        lastReadAt = lastReadAt,
        addedAt = 0,
    )

    private fun encode(data: BackupData): String =
        json.encodeToString(BackupData.serializer(), data)

    private fun padData(local: FakeLocal): BackupData =
        json.decodeFromString(BackupData.serializer(), local.text)

    /** 从 fake 云端取出「分片部分」拼成整库，用于断言云端最终状态。 */
    private fun partsOf(store: FakeStore): Map<String, ByteArray> =
        store.files.filterKeys { BackupLayout.isManaged(it) }

    /** 直接往 fake 云端写一份完整的 v2 布局（不经过引擎，用来模拟别人写坏的状态）。 */
    private fun writeRemote(store: FakeStore, data: BackupData) {
        val parts = BackupLayout.split(data)
        val hashes = BackupLayout.hashes(parts)
        for ((path, bytes) in parts) store.files[path] = bytes
        store.files[BackupLayout.MANIFEST] = BackupManifestCodec.encode(
            BackupManifest(
                schema = data.schema,
                books = data.books.size,
                generatedAt = 0L,
                files = hashes.entries.sortedBy { it.key }.map {
                    BackupManifestFile(it.key, it.value, parts.getValue(it.key).size.toLong())
                },
            ),
        )
    }

    // ---------- fakes ----------

    private class FakeLocal(data: BackupData) : LocalBackup {
        var text: String = Json { ignoreUnknownKeys = true; prettyPrint = true }
            .encodeToString(BackupData.serializer(), data)
        var imports = 0

        override suspend fun exportText(): String = text

        override suspend fun importText(text: String) {
            this.text = text
            imports++
        }
    }

    private class FakeBaseline : IncrementalBaselineStore {
        private var value = IncrementalBaseline()

        override fun load(): IncrementalBaseline = value

        override fun save(baseline: IncrementalBaseline) {
            value = baseline
        }
    }

    private class FakeStore : RemoteStore {
        val files = LinkedHashMap<String, ByteArray>()
        val etags = LinkedHashMap<String, String>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val deletes = mutableListOf<String>()

        /** 还剩几次「写清单时被抢」的模拟次数。 */
        var conflictsOnManifestWrite = 0

        private var version = 0

        override fun read(path: String): RemoteFile {
            reads += path
            val bytes = files[path] ?: return RemoteFile(exists = false)
            return RemoteFile(exists = true, bytes = bytes, etag = etags[path])
        }

        override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): PutResult {
            if (path == BackupLayout.MANIFEST && conflictsOnManifestWrite > 0) {
                conflictsOnManifestWrite--
                version++
                etags[path] = "etag-$version"
                return PutResult.PreconditionFailed
            }
            if (createOnly && files.containsKey(path)) return PutResult.PreconditionFailed
            if (!ifMatch.isNullOrEmpty() && etags[path] != ifMatch) return PutResult.PreconditionFailed
            files[path] = bytes.copyOf()
            version++
            etags[path] = "etag-$version"
            writes += path
            return PutResult.Ok(etags[path])
        }

        override fun delete(path: String): Boolean {
            deletes += path
            files.remove(path)
            etags.remove(path)
            version++
            return true
        }
    }
}
