package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * L2-2 同步历史落盘的规则测试（纯 JVM，不碰 Android Context）。
 *
 * 这里锁的不是「能写能读」，而是三件会让列表变成谎话的事：
 * - 条数上限之外必须淘汰最旧的，不能把刚同步的那条挤掉；
 * - 同 syncId 只能有一行（重复补写不能出现两条一样的记录）；
 * - 文件坏了返回空列表而不是抛异常。
 */
class SyncHistoryFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val root: File get() = folder.root

    private fun entry(id: String, at: Long, pushed: Int = 0) = SyncHistoryEntry(
        syncId = id,
        finishedAt = at,
        actionName = if (pushed > 0) SyncAction.UPLOADED.name else SyncAction.NO_CHANGE.name,
        message = "msg-$id",
        pushed = pushed,
        totalFiles = 40,
    )

    @Test
    fun `追加后按时间倒序读回`() {
        SyncHistoryFiles.append(root, entry("100", 100L))
        SyncHistoryFiles.append(root, entry("300", 300L))
        SyncHistoryFiles.append(root, entry("200", 200L))

        val list = SyncHistoryFiles.list(root, Int.MAX_VALUE)
        assertEquals(listOf("300", "200", "100"), list.map { it.syncId })
        assertEquals("msg-300", list.first().message)
        assertEquals(40, list.first().totalFiles)
    }

    @Test
    fun `同 syncId 重复追加只保留一行且内容取最新`() {
        SyncHistoryFiles.append(root, entry("100", 100L, pushed = 1))
        SyncHistoryFiles.append(root, entry("100", 100L, pushed = 5))

        val list = SyncHistoryFiles.list(root, Int.MAX_VALUE)
        assertEquals(1, list.size)
        assertEquals(5, list.single().pushed)
    }

    @Test
    fun `超过上限淘汰最旧的一条`() {
        // 先写满 20 条（时间递增），再追加第 21 条
        (1..SyncHistoryFiles.KEEP).forEach { i ->
            SyncHistoryFiles.append(root, entry("id-$i", i.toLong()))
        }
        val list = SyncHistoryFiles.append(root, entry("newest", 999L))

        assertEquals(SyncHistoryFiles.KEEP, list.size)
        assertEquals("newest", list.first().syncId)
        assertFalse(list.any { it.syncId == "id-1" })
        assertTrue(list.any { it.syncId == "id-2" })
    }

    @Test
    fun `文件不存在时返回空列表`() {
        assertTrue(SyncHistoryFiles.list(root).isEmpty())
    }

    @Test
    fun `文件损坏时返回空列表而不抛异常`() {
        File(root, "sync-history.json").writeText("{ 这不是 json", Charsets.UTF_8)
        assertTrue(SyncHistoryFiles.list(root).isEmpty())
    }

    @Test
    fun `损坏的文件被新记录覆盖后恢复正常`() {
        File(root, "sync-history.json").writeText("garbage", Charsets.UTF_8)

        val list = SyncHistoryFiles.append(root, entry("100", 100L))

        assertEquals(1, list.size)
        assertEquals("100", SyncHistoryFiles.list(root).single().syncId)
    }

    @Test
    fun `失败条目保留原因且不计入计数`() {
        val failed = SyncHistoryEntry.failure("100-f", 100L, "网络不可达")

        val list = SyncHistoryFiles.append(root, failed)

        val read = list.single()
        assertTrue(read.failed)
        assertEquals("网络不可达", read.errorMessage)
        assertEquals(0, read.counters.transferred)
        assertTrue(read.counters.isZeroTransfer)
    }

    @Test
    fun `成功记录能完整转换成历史条目`() {
        val record = SyncConflictRecord(
            syncId = "777",
            finishedAt = 777L,
            actionName = SyncAction.MERGED.name,
            message = "已合并",
            pushed = 2,
            pulled = 3,
            deleted = 1,
            totalFiles = 42,
            localApplied = true,
            conflicts = listOf(SyncConflict.bookTitle("A", "B", key = "book|1|u")),
            resolved = 2,
        )

        val entry = SyncHistoryEntry.of(record)

        assertEquals("777", entry.syncId)
        assertEquals(2, entry.pushed)
        assertEquals(3, entry.pulled)
        assertEquals(1, entry.deleted)
        assertEquals(1, entry.conflicts)
        assertEquals(2, entry.resolved)
        assertTrue(entry.localApplied)
        assertEquals(6, entry.counters.transferred)
        assertFalse(entry.failed)
    }

    @Test
    fun `清空后列表为空`() {
        SyncHistoryFiles.append(root, entry("100", 100L))
        SyncHistoryFiles.clear(root)
        assertTrue(SyncHistoryFiles.list(root).isEmpty())
    }
}
