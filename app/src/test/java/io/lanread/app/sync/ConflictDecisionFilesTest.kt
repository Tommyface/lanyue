package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * L2-1 裁决落盘的规则测试（纯 JVM，不碰 Android Context）。
 *
 * 重点不在「能存能读」，而在几件会直接导致用户选择白丢的事：
 * - 同 key 重复裁决必须覆盖而不是追加；
 * - 条数上限之外按裁决时间淘汰，不能把最新一条挤掉；
 * - 文件坏掉时返回空表而不是抛异常（一次存不上最多多报一次冲突，不能让同步失败）。
 */
class ConflictDecisionFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `写入后能按 key 读回`() {
        val file = File(folder.root, "sync-decisions.json")

        ConflictDecisionFiles.put(file, decision("book|1|a", ConflictChoice.KEEP_LOCAL, 100L))

        val loaded = ConflictDecisionFiles.load(file)
        assertEquals(1, loaded.size)
        assertEquals(ConflictChoice.KEEP_LOCAL, loaded.getValue("book|1|a").choice)
        assertEquals(100L, loaded.getValue("book|1|a").decidedAt)
    }

    @Test
    fun `同 key 再次裁决覆盖旧选择`() {
        val file = File(folder.root, "sync-decisions.json")

        ConflictDecisionFiles.put(file, decision("source|http://a", ConflictChoice.KEEP_LOCAL, 100L))
        ConflictDecisionFiles.put(file, decision("source|http://a", ConflictChoice.KEEP_REMOTE, 200L))

        val loaded = ConflictDecisionFiles.load(file)
        assertEquals(1, loaded.size)
        assertEquals(ConflictChoice.KEEP_REMOTE, loaded.getValue("source|http://a").choice)
        assertEquals(200L, loaded.getValue("source|http://a").decidedAt)
    }

    @Test
    fun `不同 key 互不影响`() {
        val file = File(folder.root, "sync-decisions.json")

        ConflictDecisionFiles.put(file, decision("book|1|a", ConflictChoice.KEEP_LOCAL, 100L))
        ConflictDecisionFiles.put(file, decision("book|1|b", ConflictChoice.KEEP_REMOTE, 200L))

        assertEquals(2, ConflictDecisionFiles.load(file).size)
    }

    @Test
    fun `超过上限时淘汰最旧的裁决`() {
        val file = File(folder.root, "sync-decisions.json")

        // 上限 200：写 205 条，时间从旧到新
        for (i in 1..205) {
            ConflictDecisionFiles.put(file, decision("book|1|k$i", ConflictChoice.KEEP_LOCAL, i.toLong()))
        }

        val loaded = ConflictDecisionFiles.load(file)
        assertEquals(200, loaded.size)
        assertNull(loaded["book|1|k1"])
        assertTrue(loaded.containsKey("book|1|k205"))
    }

    @Test
    fun `文件不存在时返回空表`() {
        val file = File(folder.root, "missing.json")

        assertTrue(ConflictDecisionFiles.load(file).isEmpty())
    }

    @Test
    fun `坏文件按空表处理不抛异常`() {
        val file = File(folder.root, "sync-decisions.json")
        file.writeText("{坏了", Charsets.UTF_8)

        assertTrue(ConflictDecisionFiles.load(file).isEmpty())
        // 坏文件之后仍然能正常写入新裁决
        ConflictDecisionFiles.put(file, decision("book|1|a", ConflictChoice.KEEP_LOCAL, 1L))
        assertEquals(1, ConflictDecisionFiles.load(file).size)
    }

    @Test
    fun `clear 后不再有裁决`() {
        val file = File(folder.root, "sync-decisions.json")
        ConflictDecisionFiles.put(file, decision("book|1|a", ConflictChoice.KEEP_LOCAL, 1L))

        ConflictDecisionFiles.clear(file)

        assertTrue(!file.exists())
        assertTrue(ConflictDecisionFiles.load(file).isEmpty())
    }

    @Test
    fun `旧记录缺省字段时仍能读`() {
        val file = File(folder.root, "sync-decisions.json")
        // 模拟早期版本只写了 key/choice
        file.writeText(
            """{"version":1,"decisions":[{"key":"book|1|a","choice":"KEEP_REMOTE"}]}""",
            Charsets.UTF_8,
        )

        val loaded = ConflictDecisionFiles.load(file)
        val item = loaded.getValue("book|1|a")
        assertEquals(ConflictChoice.KEEP_REMOTE, item.choice)
        assertEquals("", item.localFingerprint)
        // 指纹为空的裁决对任何一对值都不匹配 —— 自动失效，不会误覆盖
        assertTrue(!item.matches("甲", "乙"))
    }

    private fun decision(key: String, choice: ConflictChoice, at: Long) = ConflictDecision(
        key = key,
        choice = choice,
        localFingerprint = "L",
        remoteFingerprint = "R",
        decidedAt = at,
        syncId = "sync-$at",
        summary = "测试冲突",
    )
}
