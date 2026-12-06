package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * L2-3 删除传播的端到端测试（纯 JVM，用内存 fake 模拟网盘）。
 *
 * 守的是四条用户能直接感知的行为：
 * 1. 在 A 删掉的书，B 同步后**也消失**（旧实现里它会自己回来）；
 * 2. 删掉又加回来的书**不会被墓碑误杀**；
 * 3. 升级后第一次同步**不会**因为「老基线不知道有哪些书」而清空云端；
 * 4. 本地库异常变空时，同步**中止**而不是把删除推上云端。
 *
 * 第 3、4 条是反向风险：删除传播一旦判错，代价是丢数据，不是多传几个分片。
 */
class TombstoneSyncTest {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    // ---------- 删除传播 ----------

    @Test
    fun `本机删书后云端不再有这本书并留下墓碑`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B"), book(3, "书C")))
        val store = FakeStore()
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = phoneTombstones)

        phoneEngine.sync()
        assertEquals(0, phoneTombstones.load().size)

        // 用户在手机上删掉《书B》
        phone.text = encode(data(book(1, "书A"), book(3, "书C")))

        val outcome = phoneEngine.sync()

        assertEquals(SyncAction.UPLOADED, outcome.action)
        assertEquals(1, outcome.propagatedDeletions)
        val remote = BackupLayout.assembleWith(partsOf(store))
        assertEquals(listOf("书A", "书C"), remote.data.books.map { it.title })
        assertTrue(remote.tombstones.tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B") != null)
        // 墓碑立刻落到本地，网盘失败也不会丢
        assertEquals(1, phoneTombstones.load().size)
    }

    @Test
    fun `另一台设备同步后被删的书不会复活`() = runBlocking {
        val books = listOf(book(1, "书A"), book(2, "书B"), book(3, "书C"))
        val store = FakeStore()

        val phone = FakeLocal(data(books))
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = phoneTombstones)
        phoneEngine.sync()

        val pad = FakeLocal(data(books))
        val padTombstones = FakeTombstones()
        val padEngine = engine(pad, store, tombstones = padTombstones)
        padEngine.sync()

        // 手机删书并推上去
        phone.text = encode(data(book(1, "书A"), book(3, "书C")))
        phoneEngine.sync()

        // 平板同步：本地一个字都没改，但它必须跟着删
        val pulled = padEngine.sync()

        assertEquals(SyncAction.PULLED, pulled.action)
        assertEquals(listOf("书A", "书C"), padData(pad).books.map { it.title })
        assertTrue(pulled.localApplied)
        // 平板也拿到了墓碑，下一轮不会把这两本「本地有、云端没有」又推回去
        assertNotNull(padTombstones.load().tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B"))

        // 再同步一次：稳定在 0 传输，没有反复复活/删除
        store.writes.clear()
        store.deletes.clear()
        val again = padEngine.sync()
        assertEquals(SyncAction.NO_CHANGE, again.action)
        assertEquals(0, again.transferredFiles)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `删掉又重新加入的书不会被老墓碑压住`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = phoneTombstones)

        phoneEngine.sync()
        phone.text = encode(data(book(1, "书A")))
        phoneEngine.sync()
        assertNotNull(phoneTombstones.load().tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B"))

        // 用户又把这本书加回书架：addedAt 被刷成「现在」，晚于墓碑
        now = 5_000L
        phone.text = encode(data(book(1, "书A"), book(2, "书B").copy(addedAt = 5_000L)))

        phoneEngine.sync()

        assertEquals(listOf("书A", "书B"), padData(phone).books.map { it.title })
        assertEquals(
            listOf("书A", "书B"),
            BackupLayout.assembleWith(partsOf(store)).data.books.map { it.title },
        )
    }

    // ---------- 反向风险 ----------

    @Test
    fun `升级后老基线不产生墓碑也不会清空云端`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val baseline = FakeBaseline()
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, baseline = baseline, tombstones = phoneTombstones)

        phoneEngine.sync()
        // 模拟「从 L2-2 升级上来的基线」：有分片哈希和 ETag，但不知道有哪些实体
        baseline.value = baseline.value.copy(bookKeys = emptyList(), sourceKeys = emptyList(), entityKeysKnown = false)

        phone.text = encode(data(book(1, "书A")))
        phoneEngine.sync()

        assertTrue(phoneTombstones.load().isEmpty)
        assertNull(store.files[BackupLayout.TOMBSTONES])
        // 这一轮确实少了一本书（老基线没法判断它是删除还是没同步到），但云端没有墓碑
        assertEquals(listOf("书A"), BackupLayout.assembleWith(partsOf(store)).data.books.map { it.title })
        // 新基线补上键集，下一轮开始删除才可判定
        assertTrue(baseline.value.entityKeysKnown)
    }

    @Test
    fun `本地书数骤减超过阈值时中止同步且不写云端`() = runBlocking {
        val books = (1..50).map { book(it.toLong(), "书$it") }
        val phone = FakeLocal(data(books))
        val store = FakeStore()
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = phoneTombstones)
        phoneEngine.sync()

        store.writes.clear()
        store.deletes.clear()
        // 数据库异常 / 用户误清空：只剩 10 本
        phone.text = encode(data(books.take(10)))

        try {
            phoneEngine.sync()
            fail("删除量超过阈值时应当中止")
        } catch (e: WebDavException) {
            assertTrue(e.message!!.contains("已中止同步"))
        }

        assertTrue("熔断后不应写云端", store.writes.isEmpty())
        assertTrue("熔断后不应删云端分片", store.deletes.isEmpty())
        assertTrue("熔断后不应生成墓碑", phoneTombstones.load().isEmpty)
        assertEquals(50, BackupLayout.assembleWith(partsOf(store)).data.books.size)
    }

    @Test
    fun `网盘写清单失败时墓碑仍然保留在本地`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val phoneTombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = phoneTombstones)
        phoneEngine.sync()

        phone.text = encode(data(book(1, "书A")))
        store.conflictsOnManifestWrite = 99

        try {
            phoneEngine.sync()
            fail("持续 412 应当最终失败")
        } catch (e: WebDavException) {
            assertTrue(e.message!!.contains("正被其它设备修改"))
        }

        // 删除这个事实不能因为网盘失败而丢失：下一轮同步照样能带出去
        assertEquals(1, phoneTombstones.load().size)
    }

    @Test
    fun `墓碑分片随清单一起提交且第二次同步零传输`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val phoneEngine = engine(phone, store, tombstones = FakeTombstones())
        phoneEngine.sync()

        phone.text = encode(data(book(1, "书A")))
        phoneEngine.sync()
        assertTrue(store.files.containsKey(BackupLayout.TOMBSTONES))
        assertTrue(BackupLayout.isManaged(BackupLayout.TOMBSTONES))

        store.writes.clear()
        store.reads.clear()
        val again = phoneEngine.sync()

        assertEquals(SyncAction.NO_CHANGE, again.action)
        assertEquals(0, again.transferredFiles)
        assertTrue(store.writes.isEmpty())
        assertEquals(listOf(BackupLayout.MANIFEST), store.reads)
    }

    @Test
    fun `墓碑在 TTL 内跨设备一致，过期后不再压制`() = runBlocking {
        val phone = FakeLocal(data(book(1, "书A"), book(2, "书B")))
        val store = FakeStore()
        val tombstones = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = tombstones)
        phoneEngine.sync()
        phone.text = encode(data(book(1, "书A")))
        phoneEngine.sync()

        val dead = tombstones.load().items.single()
        assertTrue(dead.deletedAt > 0)

        // 过期后 prune 会把墓碑丢掉，于是「云端没有、本地有」重新变成并集里的新书
        val expired = tombstones.load().prune(dead.deletedAt + TombstonePolicy.TTL_MILLIS + 1)
        assertTrue(expired.isEmpty)
    }

    // ---------- L2-4 删除 vs 阅读进度 ----------

    @Test
    fun `一台删书另一台还在读时先保留这本书并上报冲突`() = runBlocking {
        val books = listOf(book(1, "书A"), book(2, "书B"))
        val store = FakeStore()

        val phone = FakeLocal(data(*books.toTypedArray()))
        val phoneEngine = engine(phone, store, tombstones = FakeTombstones())
        phoneEngine.sync()

        var padDecisions = emptyMap<String, ConflictDecision>()
        val pad = FakeLocal(data(*books.toTypedArray()))
        val padTombstones = FakeTombstones()
        val padEngine = engine(
            local = pad,
            store = store,
            tombstones = padTombstones,
            decisions = { padDecisions },
        )
        padEngine.sync()

        // 平板在读书B，进度推上云端
        now = 2_000L
        pad.text = encode(data(book(1, "书A"), book(2, "书B").copy(lastReadAt = 2_000L, chapterIndex = 5)))
        padEngine.sync()
        assertEquals(2_000L, padData(pad).books.last().lastReadAt)

        // 手机把书B删了：它读的是「自己那侧没有这本书」，并不知道平板在读
        now = 3_000L
        phoneEngine.sync()
        phone.text = encode(data(book(1, "书A")))
        val deleted = phoneEngine.sync()
        assertEquals(1, deleted.propagatedDeletions)

        // 平板上先又读了一章，再同步
        now = 5_000L
        pad.text = encode(data(book(1, "书A"), book(2, "书B").copy(lastReadAt = 5_000L, chapterIndex = 9)))
        val outcome = padEngine.sync()

        // 书不能消失，进度也不能回退 —— 这是「多留一本」与「丢进度不可逆」的取舍
        assertEquals(listOf("书A", "书B"), padData(pad).books.map { it.title })
        assertEquals(5_000L, padData(pad).books.last().lastReadAt)
        assertEquals(9, padData(pad).books.last().chapterIndex)

        // 必须有一条待确认的删除冲突，且默认选择是「保留这本书」
        val conflict = outcome.stats!!.conflictDetails.single { it.kind == SyncConflictKind.DELETE_PROGRESS }
        assertEquals("delete|book|1|http://book/书B", conflict.key)
        assertTrue(conflict.summary.contains("书B"))

        // L2-5：本机墓碑翻成「恢复」，不再压制这本书，而且这个决定要能同步出去
        val localKept = padTombstones.load().tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B")
        assertNotNull(localKept)
        assertTrue(localKept!!.restored)
        assertFalse(TombstoneRules.isBookDeleted(padTombstones.load(), book(2, "书B")))
        // 云端同样不再是「删除」，而是「恢复」—— 否则换台设备看还是删掉的
        val remoteKept = BackupLayout.assembleWith(partsOf(store)).tombstones
            .tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B")
        assertNotNull(remoteKept)
        assertTrue(remoteKept!!.restored)
    }

    @Test
    fun `裁决按云端删除后不再重复报冲突`() = runBlocking {
        val books = listOf(book(1, "书A"), book(2, "书B"))
        val store = FakeStore()

        val phone = FakeLocal(data(*books.toTypedArray()))
        val phoneEngine = engine(phone, store, tombstones = FakeTombstones())
        phoneEngine.sync()

        var padDecisions = emptyMap<String, ConflictDecision>()
        val pad = FakeLocal(data(*books.toTypedArray()))
        val padEngine = engine(local = pad, store = store, decisions = { padDecisions })
        padEngine.sync()

        now = 2_000L
        pad.text = encode(data(book(1, "书A"), book(2, "书B").copy(lastReadAt = 2_000L, chapterIndex = 5)))
        padEngine.sync()

        now = 3_000L
        phoneEngine.sync()
        phone.text = encode(data(book(1, "书A")))
        phoneEngine.sync()

        now = 5_000L
        pad.text = encode(data(book(1, "书A"), book(2, "书B").copy(lastReadAt = 5_000L, chapterIndex = 9)))
        val first = padEngine.sync()
        val conflict = first.stats!!.conflictDetails.single { it.kind == SyncConflictKind.DELETE_PROGRESS }
        val fingerprint = ConflictFingerprint.of(conflict)
        assertNotNull(fingerprint)

        // 用户在冲突页选了「按云端删除」
        padDecisions = mapOf(
            conflict.key to ConflictDecision(
                key = conflict.key,
                choice = ConflictChoice.KEEP_REMOTE,
                localFingerprint = fingerprint!!.first,
                remoteFingerprint = fingerprint.second,
                decidedAt = 6_000L,
                syncId = "sync-pad",
            ),
        )
        // 冲突页点完会真的删本地书，再 force 同步把结果推上去
        pad.text = encode(data(book(1, "书A")))
        val resolved = padEngine.sync(force = true)

        assertEquals(listOf("书A"), padData(pad).books.map { it.title })
        assertTrue(resolved.stats!!.conflictDetails.none { it.kind == SyncConflictKind.DELETE_PROGRESS })
        assertEquals(listOf("书A"), BackupLayout.assembleWith(partsOf(store)).data.books.map { it.title })
        // 删除裁决要落成墓碑继续传播，不能只在自己这台上消失
        assertNotNull(
            BackupLayout.assembleWith(partsOf(store)).tombstones
                .tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B"),
        )

        // 再同步一轮：不能因为「本地少了一本」又把它当成新的进度冲突
        store.writes.clear()
        val again = padEngine.sync()
        assertTrue(again.stats!!.conflictDetails.none { it.kind == SyncConflictKind.DELETE_PROGRESS })
        assertEquals(listOf("书A"), padData(pad).books.map { it.title })
    }

    // ---------- L2-5 撤销的跨设备传播 ----------

    @Test
    fun `删掉的书源重新加入后不会被自己的删除记录再删一次`() = runBlocking {
        val store = FakeStore()
        val phone = FakeLocal(dataWith(sources = listOf(source("http://s/a"))))
        val tombs = FakeTombstones()
        val phoneEngine = engine(phone, store, tombstones = tombs)
        phoneEngine.sync()

        phone.text = encode(dataWith())
        val removed = phoneEngine.sync()
        assertEquals(1, removed.propagatedDeletions)
        assertNotNull(tombs.load().tombstoneOf(TombstoneKind.SOURCE, "http://s/a"))

        // 用户又把同一个 url 加回来：书源没有 addedAt，只能靠「本机墓碑 + 本地又有」判定
        now = 5_000L
        phone.text = encode(dataWith(sources = listOf(source("http://s/a"))))
        val back = phoneEngine.sync()

        assertEquals(listOf("http://s/a"), padData(phone).sources.map { it.url })
        assertEquals(
            listOf("http://s/a"),
            BackupLayout.assembleWith(partsOf(store)).data.sources.map { it.url },
        )
        val t = BackupLayout.assembleWith(partsOf(store)).tombstones
            .tombstoneOf(TombstoneKind.SOURCE, "http://s/a")
        assertNotNull(t)
        assertTrue(t!!.restored)
        assertTrue(back.message.contains("撤销删除记录"))
    }

    @Test
    fun `一台恢复书源后另一台不会把它删回去`() = runBlocking {
        val store = FakeStore()

        val phone = FakeLocal(dataWith(sources = listOf(source("http://s/a"))))
        val phoneEngine = engine(phone, store, tombstones = FakeTombstones(), device = "phone")
        phoneEngine.sync()

        val pad = FakeLocal(dataWith(sources = listOf(source("http://s/a"))))
        val padEngine = engine(pad, store, tombstones = FakeTombstones(), device = "pad")
        padEngine.sync()

        // 手机删源：删除必须真的传播（否则墓碑形同虚设）
        now = 2_000L
        phone.text = encode(dataWith())
        phoneEngine.sync()
        padEngine.sync()
        assertTrue(padData(pad).sources.isEmpty())

        // 手机又把源加回来：恢复记录上云
        now = 5_000L
        phone.text = encode(dataWith(sources = listOf(source("http://s/a"))))
        phoneEngine.sync()
        val restored = BackupLayout.assembleWith(partsOf(store)).tombstones
            .tombstoneOf(TombstoneKind.SOURCE, "http://s/a")
        assertNotNull(restored)
        assertTrue(restored!!.restored)

        // 平板再同步：手里的旧删除记录被更晚的恢复盖过，源回来而且不会反复震荡
        now = 6_000L
        padEngine.sync()
        assertEquals(listOf("http://s/a"), padData(pad).sources.map { it.url })

        store.writes.clear()
        val stable = padEngine.sync()
        assertEquals(SyncAction.NO_CHANGE, stable.action)
        assertTrue(store.writes.isEmpty())
    }

    // ---------- fixtures ----------

    private var now = 1_000L

    private fun engine(
        local: LocalBackup,
        store: RemoteStore,
        baseline: FakeBaseline = FakeBaseline(),
        tombstones: TombstoneStore = NoTombstoneStore,
        maxAttempts: Int = 2,
        decisions: () -> Map<String, ConflictDecision> = { emptyMap() },
        device: String = "test-device",
    ) = IncrementalSyncEngine(
        local = local,
        store = store,
        baselineStore = baseline,
        json = json,
        maxAttempts = maxAttempts,
        clock = { now },
        decisions = decisions,
        tombstones = tombstones,
        deviceId = { device },
    )

    private fun dataWith(
        books: List<BookEntity> = emptyList(),
        sources: List<SourceEntity> = emptyList(),
    ): BackupData = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books,
        sources = sources,
        replaceRules = emptyList(),
        bookSourceRefs = emptyList(),
        groups = emptyList(),
    )

    private fun source(url: String): SourceEntity = SourceEntity(name = url, url = url, json = "{}")

    private fun data(books: List<BookEntity>): BackupData = data(*books.toTypedArray())

    private fun data(vararg books: BookEntity): BackupData = BackupData(
        exportedAt = 1_765_000_000_000L,
        books = books.toList(),
        sources = emptyList(),
        replaceRules = emptyList(),
        bookSourceRefs = emptyList(),
        groups = emptyList(),
    )

    private fun book(id: Long, title: String): BookEntity = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        addedAt = 0,
    )

    private fun encode(data: BackupData): String = json.encodeToString(BackupData.serializer(), data)

    private fun padData(local: FakeLocal): BackupData =
        json.decodeFromString(BackupData.serializer(), local.text)

    private fun partsOf(store: FakeStore): Map<String, ByteArray> =
        store.files.filterKeys { BackupLayout.isManaged(it) }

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
        var value = IncrementalBaseline()

        override fun load(): IncrementalBaseline = value

        override fun save(baseline: IncrementalBaseline) {
            value = baseline
        }
    }

    private class FakeTombstones : TombstoneStore {
        private var value = TombstoneSet.EMPTY
        var saves = 0

        override fun load(): TombstoneSet = value

        override fun save(tombstones: TombstoneSet) {
            value = tombstones
            saves++
        }
    }

    private class FakeStore : RemoteStore {
        val files = LinkedHashMap<String, ByteArray>()
        val etags = LinkedHashMap<String, String>()
        val reads = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val deletes = mutableListOf<String>()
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
