package io.lanread.app.sync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * L1-4 冲突副本落盘测试（纯 JVM，用临时目录当 filesDir）。
 *
 * 守三件事：
 * 1. **一次同步一个目录 + 一份 index** —— 进程被杀后还能按 syncId 找回来；
 * 2. **保留最近 3 次** —— 诊断信息不能无限增长；
 * 3. **坏掉的 index 不连坐** —— 手改坏一个目录，不该让「查看冲突」整页打不开。
 */
class SyncConflictStoreTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(System.getProperty("java.io.tmpdir"), "lanyue-conflicts-${System.nanoTime()}")
        root.mkdirs()
    }

    @After
    fun tearDown() {
        runCatching { root.deleteRecursively() }
    }

    private fun conflict(index: Int = 1): SyncConflict = SyncConflict.bookTitle(
        localTitle = "书$index",
        remoteTitle = "书$index（改）",
        localRecord = "{\"title\":\"书$index\"}",
        remoteRecord = "{\"title\":\"书$index（改）\"}",
    )

    private fun record(id: String, at: Long, conflicts: List<SyncConflict> = listOf(conflict())) =
        SyncConflictRecord(
            syncId = id,
            finishedAt = at,
            actionName = SyncAction.MERGED.name,
            message = "已合并两端改动",
            pushed = 3,
            pulled = 2,
            deleted = 1,
            totalFiles = 40,
            localApplied = true,
            conflicts = conflicts,
        )

    @Test
    fun `落盘后生成索引与每条冲突的副本文件`() {
        val saved = ConflictFiles.save(root, record("100", 100L))

        assertEquals(1, saved.conflicts.size)
        assertEquals("01-book_title.txt", saved.conflicts[0].copyName)

        val dir = File(root, "100")
        assertTrue(File(dir, "index.json").exists())
        assertTrue(File(dir, "01-book_title.txt").exists())
    }

    @Test
    fun `副本正文分本地与云端两段`() {
        val saved = ConflictFiles.save(root, record("200", 200L))
        val text = ConflictFiles.readCopy(root, saved, saved.conflicts[0])

        assertNotNull(text)
        assertTrue(text!!.contains("本地版本"))
        assertTrue(text.contains("云端版本"))
        assertTrue(text.contains("书1（改）"))
    }

    @Test
    fun `按完成时间倒序取最近一次`() {
        ConflictFiles.save(root, record("300", 300L))
        ConflictFiles.save(root, record("500", 500L))
        ConflictFiles.save(root, record("400", 400L))

        assertEquals("500", ConflictFiles.latest(root)!!.syncId)
        assertEquals(listOf("500", "400", "300"), ConflictFiles.list(root).map { it.syncId })
    }

    @Test
    fun `只保留最近三次`() {
        (1..5).forEach { ConflictFiles.save(root, record("$it", it.toLong())) }

        assertEquals(3, ConflictFiles.list(root).size)
        assertTrue(root.listFiles()!!.map { it.name }.containsAll(listOf("5", "4", "3")))
        assertTrue(!File(root, "1").exists())
    }

    @Test
    fun `坏掉的索引被跳过而不是让整页失败`() {
        ConflictFiles.save(root, record("600", 600L))
        val broken = File(root, "700").apply { mkdirs() }
        File(broken, "index.json").writeText("{ 不是 JSON", Charsets.UTF_8)

        assertEquals(1, ConflictFiles.list(root).size)
        assertEquals("600", ConflictFiles.latest(root)!!.syncId)
    }

    @Test
    fun `按 id 查不存在的记录返回空`() {
        assertNull(ConflictFiles.byId(root, "nope"))
        assertNull(ConflictFiles.latest(root))
    }

    @Test
    fun `没有副本名的冲突不读文件`() {
        val saved = ConflictFiles.save(root, record("800", 800L, conflicts = listOf(conflict())))
        val bare = saved.conflicts[0].copy(copyName = null)

        assertNull(ConflictFiles.readCopy(root, saved, bare))
    }
}
