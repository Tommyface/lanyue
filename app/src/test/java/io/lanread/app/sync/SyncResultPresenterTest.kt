package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L1-4 结果文案测试。
 *
 * 这里守的是一组「改文案时最容易悄悄坏掉」的判断，而不是像素：
 * 1. **0 传输必须说出来** —— 这是 L1-2 的验收口径，UI 上如果也显示「传输 0 个分片」，
 *    和「什么都没有发生」看起来没区别，用户会以为同步没跑；
 * 2. **冲突计数以结构化字段为准** —— 不是数 `conflicts` 字符串列表的长度，
 *    否则两处计数一旦不同步就说不清；
 * 3. **失败不显示计数** —— 失败时四个 0 会被误读成「同步成功但什么都没传」。
 */
class SyncResultPresenterTest {

    private fun outcome(
        action: SyncAction,
        pushed: Int = 0,
        pulled: Int = 0,
        deleted: Int = 0,
        totalFiles: Int = 0,
        localApplied: Boolean = false,
        conflicts: List<SyncConflict> = emptyList(),
        resolved: Int = 0,
        deletedEntities: Int = 0,
    ): IncrementalOutcome = IncrementalOutcome(
        action = action,
        message = "引擎说明",
        uploadedFiles = pushed,
        downloadedFiles = pulled,
        deletedFiles = deleted,
        stats = if (conflicts.isEmpty() && resolved == 0) {
            null
        } else {
            MergeStats(conflictDetails = conflicts, resolvedConflicts = resolved)
        },
        localApplied = localApplied,
        totalFiles = totalFiles,
        propagatedDeletions = deletedEntities,
    )

    @Test
    fun `首次备份展示上传片数与云端总数`() {
        val view = SyncResultPresenter.from(outcome(SyncAction.CREATED, pushed = 5, totalFiles = 5))

        assertEquals("首次备份完成", view.headline)
        assertEquals(5, view.counters.pushed)
        assertEquals(5, view.counters.transferred)
        assertTrue(view.detail.contains("本次传输 5 个分片"))
        assertTrue(view.detail.contains("云端共 5 个分片"))
        assertNull(view.conflictHint)
        assertFalse(view.isFailure)
    }

    @Test
    fun `零传输要说成 0 传输而不是省略`() {
        val view = SyncResultPresenter.from(outcome(SyncAction.NO_CHANGE, totalFiles = 42))

        assertEquals("云端已是最新", view.headline)
        assertTrue(view.counters.isZeroTransfer)
        assertTrue(view.detail.startsWith("本次 0 传输"))
        assertTrue(view.detail.contains("云端共 42 个分片"))
    }

    @Test
    fun `合并展示四个计数且冲突进入提示`() {
        val conflicts = listOf(
            SyncConflict.bookTitle("斗破苍穹", "斗破苍穹（精校版）", "{\"title\":\"斗破苍穹\"}", "{\"title\":\"斗破苍穹（精校版）\"}"),
            SyncConflict.sourceDef("笔趣阁", "{\"url\":\"a\"}", "{\"url\":\"a\",\"name\":\"b\"}"),
        )
        val view = SyncResultPresenter.from(
            outcome(SyncAction.MERGED, pushed = 3, pulled = 2, deleted = 1, totalFiles = 40, localApplied = true, conflicts = conflicts),
        )

        assertEquals("已合并两端改动", view.headline)
        assertEquals(3, view.counters.pushed)
        assertEquals(2, view.counters.pulled)
        assertEquals(1, view.counters.deleted)
        assertEquals(2, view.counters.conflicts)
        assertEquals(6, view.counters.transferred)
        assertTrue(view.detail.contains("推送 3 / 拉取 2 / 清理 1 个空分片"))
        assertTrue(view.detail.contains("已应用到本地书架"))
        assertTrue(view.hasConflicts)
        assertTrue(view.conflictHint!!.contains("2 项冲突"))
    }

    @Test
    fun `删除实体单独成句不与分片清理混淆`() {
        val view = SyncResultPresenter.from(
            outcome(SyncAction.UPLOADED, pushed = 2, deleted = 1, deletedEntities = 1, totalFiles = 20),
        )

        assertTrue(view.detail.contains("清理 1 个空分片"))
        assertTrue(view.detail.contains("删除 1 项"))
        assertEquals(1, view.counters.deletedEntities)
        // 删除实体不是传输量，不能把「传输了几个分片」算多
        assertEquals(3, view.counters.transferred)
    }

    @Test
    fun `有冲突但没留副本时如实说明`() {
        val view = SyncResultPresenter.from(
            outcome(SyncAction.MERGED, conflicts = listOf(SyncConflict.bookTitle("A", "B"))),
        )

        assertTrue(view.conflictHint!!.contains("部分未留下副本"))
    }

    @Test
    fun `失败不展示计数`() {
        val view = SyncResultPresenter.failure("HTTP 401 鉴权失败")

        assertTrue(view.isFailure)
        assertFalse(view.showCounters)
        assertEquals("同步失败", view.headline)
        assertEquals("HTTP 401 鉴权失败", view.detail)
        assertNull(view.conflictHint)
    }

    @Test
    fun `失败原因空白时给兜底文案`() {
        val view = SyncResultPresenter.failure("   ")
        assertEquals("原因未知，可稍后重试", view.detail)
    }

    @Test
    fun `落盘记录能还原成同一套视图`() {
        val record = SyncConflictRecord(
            syncId = "1733500000000",
            finishedAt = 1733500000000L,
            actionName = SyncAction.PULLED.name,
            message = "已拉取云端改动",
            pushed = 0,
            pulled = 4,
            deleted = 0,
            totalFiles = 42,
            localApplied = true,
            conflicts = emptyList(),
        )

        val view = SyncResultPresenter.from(record)

        assertEquals(SyncAction.PULLED, view.action)
        assertEquals("已拉取云端改动", view.headline)
        assertEquals(4, view.counters.pulled)
        assertEquals("1733500000000", view.syncId)
    }

    @Test
    fun `未知动作名退化为无变化而不是崩溃`() {
        val record = SyncConflictRecord(
            syncId = "1",
            finishedAt = 1L,
            actionName = "SOMETHING_NEW",
        )

        assertEquals(SyncAction.NO_CHANGE, SyncResultPresenter.from(record).action)
    }

    @Test
    fun `无冲突时摘要为无冲突`() {
        assertEquals("无冲突", SyncResultPresenter.conflictSummary(SyncCounters()))
        assertEquals("3 项冲突", SyncResultPresenter.conflictSummary(SyncCounters(conflicts = 3)))
    }

    // ---------- L2-1：按裁决自动消化的分歧 ----------

    @Test
    fun `按裁决处理的分歧不混进冲突计数`() {
        val view = SyncResultPresenter.from(outcome(SyncAction.MERGED, pushed = 2, resolved = 2))

        // 两条分歧已经按上次选择处理掉，不该再要求用户点开冲突页
        assertEquals(0, view.counters.conflicts)
        assertEquals(2, view.counters.resolved)
        assertNull(view.conflictHint)
        assertTrue(view.detail.contains("2 条分歧按你上次的选择处理"))
        // 也不许把这 2 条算进传输分片
        assertEquals(2, view.counters.transferred)
    }

    @Test
    fun `落盘记录里的 resolved 能还原`() {
        val record = SyncConflictRecord(
            syncId = "1733500000001",
            finishedAt = 1733500000001L,
            actionName = SyncAction.MERGED.name,
            message = "已合并两端改动",
            totalFiles = 42,
            resolved = 1,
        )

        val view = SyncResultPresenter.from(record)

        assertEquals(1, view.counters.resolved)
        assertFalse(view.isFailure)
    }
}
