package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * L2-2 历史列表文案的规则测试（纯 JVM）。
 *
 * 这些断言看着琐碎，但它们正是「用户能不能一眼看懂」的全部内容：
 * 时间三档怎么写、状态标签谁优先、失败条目会不会被误显示成「0 传输」。
 */
class SyncHistoryPresenterTest {

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val c = Calendar.getInstance()
        c.clear()
        c.set(year, month - 1, day, hour, minute, 0)
        return c.timeInMillis
    }

    private fun entry(
        id: String,
        finishedAt: Long,
        action: SyncAction = SyncAction.MERGED,
        pushed: Int = 0,
        pulled: Int = 0,
        deleted: Int = 0,
        conflicts: Int = 0,
        resolved: Int = 0,
        deletedEntities: Int = 0,
        failed: Boolean = false,
        message: String = "",
    ) = SyncHistoryEntry(
        syncId = id,
        finishedAt = finishedAt,
        actionName = action.name,
        message = message,
        pushed = pushed,
        pulled = pulled,
        deleted = deleted,
        totalFiles = 42,
        conflicts = conflicts,
        resolved = resolved,
        deletedEntities = deletedEntities,
        failed = failed,
        errorMessage = if (failed) message else "",
    )

    private val now = at(2026, 12, 6, 15, 0)

    @Test
    fun `时间分成今天 昨天 月日三档`() {
        val today = SyncHistoryPresenter.row(entry("a", at(2026, 12, 6, 9, 5)), now, true)
        val yesterday = SyncHistoryPresenter.row(entry("b", at(2026, 12, 5, 21, 40)), now, true)
        val older = SyncHistoryPresenter.row(entry("c", at(2026, 11, 30, 8, 0)), now, true)

        assertEquals("今天 09:05", today.timeLabel)
        assertEquals("昨天 21:40", yesterday.timeLabel)
        assertEquals("11-30 08:00", older.timeLabel)
        assertEquals("2026-11-30 08:00:00", older.fullTime)
    }

    @Test
    fun `跨年也按今天规则处理`() {
        val row = SyncHistoryPresenter.row(
            entry("a", at(2026, 1, 1, 0, 3)),
            at(2026, 1, 1, 8, 0),
            true,
        )
        assertEquals("今天 00:03", row.timeLabel)
    }

    @Test
    fun `状态标签优先级 失败 高于 冲突 高于 按选择处理`() {
        val failed = SyncHistoryPresenter.row(
            entry("a", now, conflicts = 2, resolved = 1, failed = true, message = "网络不可达"),
            now,
            false,
        )
        val conflicting = SyncHistoryPresenter.row(entry("b", now, conflicts = 2, resolved = 1), now, true)
        val resolved = SyncHistoryPresenter.row(entry("c", now, resolved = 3), now, true)

        assertEquals("没有同步成功", failed.statusLabel)
        assertEquals("同步失败", failed.actionLabel)
        assertEquals("需处理 2 条冲突", conflicting.statusLabel)
        assertEquals("已按你的选择处理 3 条", resolved.statusLabel)
        assertFalse(failed.copiesAvailable)
    }

    @Test
    fun `0 传输与有更新分别给出不同标签`() {
        val zero = SyncHistoryPresenter.row(entry("a", now, action = SyncAction.NO_CHANGE), now, true)
        val updated = SyncHistoryPresenter.row(entry("b", now, pushed = 3, pulled = 1), now, true)

        assertEquals("本次 0 传输", zero.statusLabel)
        assertEquals("已更新 4 个分片", updated.statusLabel)
        assertEquals("云端已是最新", zero.actionLabel)
        assertEquals("已合并两端改动", updated.actionLabel)
    }

    @Test
    fun `五个动作的中文标签与结果卡一致`() {
        fun label(action: SyncAction) =
            SyncHistoryPresenter.row(entry("x", now, action = action), now, true).actionLabel

        assertEquals("首次备份完成", label(SyncAction.CREATED))
        assertEquals("已推送本地改动", label(SyncAction.UPLOADED))
        assertEquals("已拉取云端改动", label(SyncAction.PULLED))
        assertEquals("已合并两端改动", label(SyncAction.MERGED))
        assertEquals("云端已是最新", label(SyncAction.NO_CHANGE))
    }

    @Test
    fun `未知动作名不崩溃 退化成同步完成`() {
        val raw = entry("a", now).copy(actionName = "SOMETHING_NEW")
        assertEquals("同步完成", SyncHistoryPresenter.row(raw, now, true).actionLabel)
    }

    @Test
    fun `副标题带删除数 云端分片与本地应用标记`() {
        val row = SyncHistoryPresenter.row(
            entry("a", now, pushed = 3, pulled = 1, deleted = 2).copy(localApplied = true),
            now,
            true,
        )

        assertEquals("推送 3 · 拉取 1 · 清理 2 个空分片 · 云端共 42 个分片 · 已应用到本地书架", row.subtitle)
    }

    @Test
    fun `删除实体数与清理分片数分开显示`() {
        // 「云端少了 2 个分片」和「书架少了 1 本书」是两件事。
        // 用户看到「删除了 2」去翻书架，结果一本没少，就会怀疑同步坏了。
        val row = SyncHistoryPresenter.row(
            entry("a", now, pushed = 1, deleted = 3, deletedEntities = 1),
            now,
            true,
        )

        assertTrue(row.subtitle.contains("清理 3 个空分片"))
        assertTrue(row.subtitle.contains("删除 1 项"))
        assertFalse(row.subtitle.contains("删除 3"))
    }

    @Test
    fun `删除项数不改写状态标签`() {
        // 删书这一轮一定伴随分片变动（少一个书片、多一个墓碑片），
        // 所以状态标签仍然按分片说话，删除数只出现在副标题里。
        val row = SyncHistoryPresenter.row(entry("a", now, pushed = 2, deletedEntities = 1), now, true)

        assertEquals("已更新 2 个分片", row.statusLabel)
        assertTrue(row.subtitle.contains("删除 1 项"))
    }

    @Test
    fun `失败条目不显示云端分片与推送数`() {
        val row = SyncHistoryPresenter.row(
            entry("a", now, failed = true, pushed = 0, message = "鉴权失败：401"),
            now,
            true,
        )

        assertEquals("推送 0 · 拉取 0 · 未产生改动", row.subtitle)
        assertEquals("鉴权失败：401", row.message)
        assertTrue(row.isFailure)
    }

    @Test
    fun `详情是否可看由调用方按副本是否存在决定`() {
        val e = entry("a", now, conflicts = 1)

        assertTrue(SyncHistoryPresenter.row(e, now, true).copiesAvailable)
        assertFalse(SyncHistoryPresenter.row(e, now, false).copiesAvailable)
        assertTrue(SyncHistoryPresenter.row(e, now, false).hasConflicts)
    }

    @Test
    fun `多行保持传入顺序且共用同一个 now`() {
        val list = listOf(
            entry("a", at(2026, 12, 6, 9, 0)),
            entry("b", at(2026, 12, 5, 9, 0)),
        )
        val rows = SyncHistoryPresenter.rows(list, now) { it == "a" }

        assertEquals(listOf("a", "b"), rows.map { it.syncId })
        assertEquals("今天 09:00", rows[0].timeLabel)
        assertEquals("昨天 09:00", rows[1].timeLabel)
        assertTrue(rows[0].copiesAvailable)
        assertFalse(rows[1].copiesAvailable)
    }

    @Test
    fun `摘要统计最近失败与连续 0 传输`() {
        val entries = listOf(
            entry("d", at(2026, 12, 6, 14, 0), action = SyncAction.NO_CHANGE),
            entry("c", at(2026, 12, 6, 13, 0), action = SyncAction.NO_CHANGE),
            entry("b", at(2026, 12, 6, 12, 0), pushed = 4),
            entry("a", at(2026, 12, 6, 11, 0), failed = true, message = "网络不可达"),
        )

        val summary = SyncHistoryPresenter.summary(entries)

        assertEquals(4, summary.total)
        assertEquals(at(2026, 12, 6, 14, 0), summary.lastAt)
        assertEquals(at(2026, 12, 6, 14, 0), summary.lastSuccessAt)
        assertEquals(1, summary.recentFailures)
        assertEquals(2, summary.zeroStreak)
    }

    @Test
    fun `连续 0 传输被一次失败打断`() {
        val entries = listOf(
            entry("c", at(2026, 12, 6, 14, 0), failed = true, message = "超时"),
            entry("b", at(2026, 12, 6, 13, 0), action = SyncAction.NO_CHANGE),
            entry("a", at(2026, 12, 6, 12, 0), action = SyncAction.NO_CHANGE),
        )

        val summary = SyncHistoryPresenter.summary(entries)

        assertEquals(0, summary.zeroStreak)
        assertEquals(at(2026, 12, 6, 13, 0), summary.lastSuccessAt)
    }

    @Test
    fun `空历史摘要全为零且入口文案不空白`() {
        val summary = SyncHistoryPresenter.summary(emptyList())

        assertEquals(0, summary.total)
        assertFalse(summary.hasHistory)
        assertEquals("还没有同步记录", SyncHistoryPresenter.summaryLine(summary, now))
    }

    @Test
    fun `入口文案在最近有失败时优先提示失败`() {
        val entries = listOf(
            entry("b", at(2026, 12, 6, 14, 0), failed = true, message = "超时"),
            entry("a", at(2026, 12, 6, 13, 0), action = SyncAction.NO_CHANGE),
        )

        val line = SyncHistoryPresenter.summaryLine(SyncHistoryPresenter.summary(entries), now)

        assertTrue(line.startsWith("最近一次 今天 14:00"))
        assertTrue(line.contains("1 次失败"))
    }

    @Test
    fun `连续三次 0 传输时入口文案强调 0 传输`() {
        val entries = (0..2).map { i ->
            entry("id-$i", at(2026, 12, 6, 12 + i, 0), action = SyncAction.NO_CHANGE)
        }

        val line = SyncHistoryPresenter.summaryLine(SyncHistoryPresenter.summary(entries), now)

        assertTrue(line.contains("已连续 3 次 0 传输"))
    }

    @Test
    fun `单条记录也能给出完整行`() {
        val row = SyncHistoryPresenter.row(
            entry("a", at(2026, 12, 6, 14, 32), message = "已合并两端改动"),
            now,
            true,
        )

        assertEquals("今天 14:32", row.timeLabel)
        assertEquals("已合并两端改动", row.message)
        assertEquals("推送 0 · 拉取 0 · 云端共 42 个分片", row.subtitle)
        assertFalse(row.isFailure)
    }
}
