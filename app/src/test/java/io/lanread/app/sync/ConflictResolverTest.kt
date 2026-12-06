package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * L2-1 裁决翻译层的场景测试。
 *
 * 这里锁的是「点了按钮之后，到底往库里写什么」：
 * - 值必须取自**冲突副本**，不能取自当前库（输掉一方的值已经不在库里了）；
 * - 书名裁决不许连带改进度；
 * - 没有稳定 key / 副本坏掉的旧记录必须明确拒绝，而不是静默当成已解决。
 */
class ConflictResolverTest {

    // ---------- 书名 ----------

    @Test
    fun `保留本地书名时计划写本地那一侧的名字`() {
        val conflict = bookConflict(localTitle = "三体（本地版）", remoteTitle = "三体（云端版）")

        val resolved = ConflictResolver.resolve(
            conflict = conflict,
            choice = ConflictChoice.KEEP_LOCAL,
            syncId = "sync-1",
            now = 1_765_000_000_000L,
        )

        val plan = resolved.plan as ResolvePlan.BookTitle
        assertEquals("三体（本地版）", plan.title)
        // mergeKey 是合并器判重键，不带 "book|" 前缀
        assertEquals("1|http://book/三体", plan.mergeKey)
        assertEquals("已在本机保留本地书名《三体（本地版）》", resolved.message)
    }

    @Test
    fun `保留云端书名时计划写云端那一侧的名字`() {
        val conflict = bookConflict(localTitle = "三体（本地版）", remoteTitle = "三体（云端版）")

        val resolved = ConflictResolver.resolve(
            conflict = conflict,
            choice = ConflictChoice.KEEP_REMOTE,
            syncId = "sync-1",
            now = 1L,
        )

        assertEquals("三体（云端版）", (resolved.plan as ResolvePlan.BookTitle).title)
        assertTrue(resolved.message.contains("云端"))
    }

    @Test
    fun `裁决里的指纹与当前两端值对得上`() {
        val conflict = bookConflict(localTitle = "甲", remoteTitle = "乙")

        val resolved = ConflictResolver.resolve(conflict, ConflictChoice.KEEP_LOCAL, "sync-1", 1L)

        assertEquals("book|1|http://book/三体", resolved.decision.key)
        assertTrue(resolved.decision.matches("甲", "乙"))
        // 值一变就不再匹配，下一轮必须重新上报
        assertTrue(!resolved.decision.matches("甲改过", "乙"))
    }

    @Test
    fun `两端书名已经一致时只保存裁决不写库`() {
        val conflict = bookConflict(localTitle = "同名", remoteTitle = "同名")

        val resolved = ConflictResolver.resolve(conflict, ConflictChoice.KEEP_LOCAL, "sync-1", 1L)

        assertNull(resolved.plan)
        assertEquals("两端书名已经一致，无需改动", resolved.message)
        assertNotNull(resolved.decision)
    }

    @Test
    fun `旧记录没有稳定 key 时拒绝裁决`() {
        val conflict = bookConflict(localTitle = "甲", remoteTitle = "乙", key = "")

        try {
            ConflictResolver.resolve(conflict, ConflictChoice.KEEP_LOCAL, "sync-1", 1L)
            fail("旧记录不应被当作可裁决")
        } catch (e: ConflictResolver.UnresolvableException) {
            assertTrue(e.message!!.contains("旧版本"))
        }
    }

    @Test
    fun `副本记录损坏时拒绝裁决`() {
        val conflict = bookConflict(localTitle = "甲", remoteTitle = "乙")
            .copy(localRecord = "{不是合法 json")

        try {
            ConflictResolver.resolve(conflict, ConflictChoice.KEEP_LOCAL, "sync-1", 1L)
            fail("坏副本不应被应用")
        } catch (e: ConflictResolver.UnresolvableException) {
            assertTrue(e.message!!.contains("副本"))
        }
    }

    // ---------- 书源 ----------

    @Test
    fun `保留本地书源时计划整段换回本地 json`() {
        val conflict = sourceConflict(localJson = """{"rule":"local"}""", remoteJson = """{"rule":"remote"}""")

        val resolved = ConflictResolver.resolve(conflict, ConflictChoice.KEEP_LOCAL, "sync-1", 1L)

        val plan = resolved.plan as ResolvePlan.SourceDef
        assertEquals("http://source/a", plan.url)
        assertEquals("""{"rule":"local"}""", plan.json)
        assertEquals("源A", plan.name)
    }

    @Test
    fun `保留云端书源时计划采用云端 json`() {
        val conflict = sourceConflict(localJson = """{"rule":"local"}""", remoteJson = """{"rule":"remote"}""")

        val resolved = ConflictResolver.resolve(conflict, ConflictChoice.KEEP_REMOTE, "sync-1", 1L)

        assertEquals("""{"rule":"remote"}""", (resolved.plan as ResolvePlan.SourceDef).json)
        assertTrue(resolved.message.contains("云端"))
    }

    @Test
    fun `两端书源定义已经一致时不写库`() {
        val conflict = sourceConflict(localJson = "{}", remoteJson = "{}")

        val resolved = ConflictResolver.resolve(conflict, ConflictChoice.KEEP_REMOTE, "sync-1", 1L)

        assertNull(resolved.plan)
    }

    // ---------- fixtures ----------

    private fun bookConflict(
        localTitle: String,
        remoteTitle: String,
        key: String = SyncConflict.bookKey("1|http://book/三体"),
    ): SyncConflict = SyncConflict.bookTitle(
        localTitle = localTitle,
        remoteTitle = remoteTitle,
        localRecord = json.encodeToString(BookEntity.serializer(), book(1, localTitle)),
        remoteRecord = json.encodeToString(BookEntity.serializer(), book(9, remoteTitle)),
        key = key,
    )

    private fun sourceConflict(localJson: String, remoteJson: String): SyncConflict =
        SyncConflict.sourceDef(
            name = "源A",
            localRecord = json.encodeToString(SourceEntity.serializer(), source(1, localJson)),
            remoteRecord = json.encodeToString(SourceEntity.serializer(), source(5, remoteJson)),
            key = SyncConflict.sourceKey("http://source/a"),
        )

    private fun book(id: Long, title: String) = BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/三体",
    )

    private fun source(id: Long, body: String) = SourceEntity(
        id = id,
        name = "源A",
        url = "http://source/a",
        enabled = true,
        json = body,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}
