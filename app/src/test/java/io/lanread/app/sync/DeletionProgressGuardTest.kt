package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2-4 删除 vs 阅读进度裁决的单元测试（纯 JVM）。
 *
 * 守的是一句话：**别人删书，不能把我这边的进度静默清掉。**
 * 具体分四层：
 * 1. 只有「删后还读过」才算冲突，删完没碰过就老老实实跟着删；
 * 2. 冲突默认保留（宁可多留一本，也不可逆地丢进度）；
 * 3. 用户选过的那一边跨轮生效，不再反复问；
 * 4. 选了之后又读了几章 → 指纹变了，重新问一次。
 */
class DeletionProgressGuardTest {

    // ---------- 检出条件 ----------

    @Test
    fun `删后没读过不算冲突`() {
        val book = book(1, "书A").copy(lastReadAt = 1_000L)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))

        assertTrue(DeletionProgressGuard.detect(listOf(book), tombstones).isEmpty())
    }

    @Test
    fun `删后读过就算冲突`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 12)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L, device = "手机"))

        val hits = DeletionProgressGuard.detect(listOf(book), tombstones)

        assertEquals(1, hits.size)
        val hit = hits.single()
        assertEquals("1|http://book/书A", hit.mergeKey)
        assertEquals("delete|book|1|http://book/书A", hit.conflictKey)
        assertEquals("3000|12", hit.localFingerprint)
        assertEquals("deleted@2000", hit.remoteFingerprint)
    }

    @Test
    fun `删后重新加回不算冲突`() {
        // addedAt 晚于墓碑 = 用户已经明确把它加回来了，墓碑本就不该压制
        val book = book(1, "书A").copy(addedAt = 5_000L, lastReadAt = 6_000L)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))

        assertTrue(DeletionProgressGuard.detect(listOf(book), tombstones).isEmpty())
    }

    @Test
    fun `没有墓碑时不产生任何命中`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L)
        assertTrue(DeletionProgressGuard.detect(listOf(book), TombstoneSet.EMPTY).isEmpty())
    }

    @Test
    fun `多条命中按 mergeKey 排序保证跨轮稳定`() {
        val a = book(1, "书A").copy(lastReadAt = 3_000L)
        val b = book(2, "书B").copy(lastReadAt = 3_000L)
        val tombstones = tombstonesOf(
            TombstoneRules.bookTombstone(b, deletedAt = 2_000L),
            TombstoneRules.bookTombstone(a, deletedAt = 2_000L),
        )

        val hits = DeletionProgressGuard.detect(listOf(b, a), tombstones)

        assertEquals(listOf("书A", "书B"), hits.map { it.book.title })
    }

    // ---------- 未裁决：默认保留并上报 ----------

    @Test
    fun `未裁决时先保留这本书并报一条冲突`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L, device = "手机"))

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, emptyMap())

        assertEquals(setOf("1|http://book/书A"), plan.restored)
        assertEquals(1, plan.conflicts.size)
        val conflict = plan.conflicts.single()
        assertEquals(SyncConflictKind.DELETE_PROGRESS, conflict.kind)
        assertTrue(conflict.canResolve)
        assertTrue(conflict.summary.contains("书A"))
        // 报上去的冲突必须能被解析出两侧指纹，否则冲突页会给出一个点不动的按钮
        val fingerprints = ConflictFingerprint.of(conflict)
        assertNotNull(fingerprints)
        assertEquals("3000|7", fingerprints!!.first)
        assertEquals("deleted@2000", fingerprints.second)
    }

    @Test
    fun `每条保留都对应一条可裁决的冲突`() {
        // 反向约束：不能出现「书被保住但用户看不到提示」的静默保留，
        // 也不能出现「报了冲突却不在 restored 里」的假提示
        val book = book(1, "书A").copy(lastReadAt = 3_000L)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, emptyMap())

        assertEquals(1, plan.restored.size)
        assertEquals(plan.restored.size, plan.conflicts.size)
        assertEquals(0, plan.silentRestored)
    }

    // ---------- 已裁决：跨轮生效 ----------

    @Test
    fun `上次选了保留这本书就不再报冲突`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))
        val decisions = mapOf(
            "delete|book|1|http://book/书A" to decision(
                key = "delete|book|1|http://book/书A",
                choice = ConflictChoice.KEEP_LOCAL,
                local = "3000|7",
                remote = "deleted@2000",
            ),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, decisions)

        assertTrue(plan.conflicts.isEmpty())
        assertEquals(setOf("1|http://book/书A"), plan.restored)
        assertEquals(1, plan.resolvedRestored)
        // 保留但没有冲突 = 用户已经表过态，不需要再弹一次
        assertEquals(1, plan.silentRestored)
    }

    @Test
    fun `上次选了按云端删除就不再保留也不再上报`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))
        val decisions = mapOf(
            "delete|book|1|http://book/书A" to decision(
                key = "delete|book|1|http://book/书A",
                choice = ConflictChoice.KEEP_REMOTE,
                local = "3000|7",
                remote = "deleted@2000",
            ),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, decisions)

        assertTrue(plan.conflicts.isEmpty())
        assertTrue(plan.restored.isEmpty())
        assertEquals(1, plan.resolvedDeleted)
        // 确认删除的书仍在本地：引擎要据此补一条墓碑，否则本轮裁剪完，下一轮靠基差分不出这个删除
        assertEquals(listOf("1|http://book/书A"), plan.confirmedDeleted.map { it.mergeKey })
        assertFalse(plan.isEmpty)
    }

    @Test
    fun `裁决后进度又变了要重新问一次`() {
        val book = book(1, "书A").copy(lastReadAt = 9_000L, chapterIndex = 20)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))
        val stale = mapOf(
            "delete|book|1|http://book/书A" to decision(
                key = "delete|book|1|http://book/书A",
                choice = ConflictChoice.KEEP_REMOTE,
                local = "3000|7",
                remote = "deleted@2000",
            ),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, stale)

        // 用户当时看到的是「读到第 8 章」，现在读到第 21 章 —— 不能拿旧选择直接删
        assertEquals(1, plan.conflicts.size)
        assertEquals(setOf("1|http://book/书A"), plan.restored)
        assertEquals(0, plan.resolvedDeleted)
    }

    @Test
    fun `云端又删了一次要重新问`() {
        val book = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 8_000L))
        val stale = mapOf(
            "delete|book|1|http://book/书A" to decision(
                key = "delete|book|1|http://book/书A",
                choice = ConflictChoice.KEEP_LOCAL,
                local = "3000|7",
                remote = "deleted@2000",
            ),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, stale)

        assertEquals(1, plan.conflicts.size)
        assertEquals(0, plan.resolvedRestored)
    }

    @Test
    fun `别的书的裁决不会串到这本书上`() {
        val a = book(1, "书A").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val b = book(2, "书B").copy(lastReadAt = 3_000L, chapterIndex = 7)
        val tombstones = tombstonesOf(
            TombstoneRules.bookTombstone(a, deletedAt = 2_000L),
            TombstoneRules.bookTombstone(b, deletedAt = 2_000L),
        )
        val decisions = mapOf(
            "delete|book|1|http://book/书A" to decision(
                key = "delete|book|1|http://book/书A",
                choice = ConflictChoice.KEEP_REMOTE,
                local = "3000|7",
                remote = "deleted@2000",
            ),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(a, b), tombstones, decisions)

        // A 已确认删除；B 没表过态 → 保留并上报，且冲突不能串成 A
        assertEquals(setOf("1|http://book/书B"), plan.restored)
        assertEquals(1, plan.conflicts.size)
        assertTrue(plan.conflicts.single().summary.contains("书B"))
        assertEquals(1, plan.resolvedDeleted)
    }

    // ---------- 撤销墓碑 ----------

    @Test
    fun `保留只摘掉这本书的墓碑，其它删除不受影响`() {
        val a = book(1, "书A").copy(lastReadAt = 3_000L)
        val b = book(2, "书B")
        val tombstones = tombstonesOf(
            TombstoneRules.bookTombstone(a, deletedAt = 2_000L),
            TombstoneRules.bookTombstone(b, deletedAt = 2_000L),
        )

        val plan = DeletionProgressGuard.evaluate(listOf(a), tombstones, emptyMap())
        val after = tombstones.restoreBooks(plan.restored, at = 5_000L, device = "d1")

        // L2-5：撤销不是把条目删掉，而是翻成「恢复」让它能同步出去
        val kept = after.tombstoneOf(TombstoneKind.BOOK, "1|http://book/书A")
        assertNotNull(kept)
        assertTrue(kept!!.restored)
        assertFalse(TombstoneRules.isBookDeleted(after, a))
        // 没命中的那条保持原样
        val other = after.tombstoneOf(TombstoneKind.BOOK, "1|http://book/书B")
        assertNotNull(other)
        assertFalse(other!!.restored)
        assertTrue(TombstoneRules.isBookDeleted(after, b))
    }

    @Test
    fun `没有命中的时候不能误改墓碑集合`() {
        val book = book(1, "书A")
        val tombstones = tombstonesOf(
TombstoneRules.bookTombstone(book, deletedAt = 2_000L))

        val plan = DeletionProgressGuard.evaluate(listOf(book), tombstones, emptyMap())

        assertTrue(plan.isEmpty)
        // 空集合不产生新实例，调用方据此跳过落盘
        assertSame(tombstones, tombstones.restoreBooks(plan.restored, at = 5_000L))
    }

    // ---------- fixtures ----------

    private fun book(id: Long, title: String): BookEntity = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        addedAt = 0,
    )

    /** 墓碑集合的构造器是私有的，测试里统一借 `TombstoneSet.of`。 */
    private fun tombstonesOf(vararg items: Tombstone): TombstoneSet = TombstoneSet.of(items.toList())

    private fun decision(
        key: String,
        choice: ConflictChoice,
        local: String,
        remote: String,
    ): ConflictDecision = ConflictDecision(
        key = key,
        choice = choice,
        localFingerprint = local,
        remoteFingerprint = remote,
        decidedAt = 9_999L,
        syncId = "sync-1",
    )
}
