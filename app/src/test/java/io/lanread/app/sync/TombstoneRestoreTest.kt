package io.lanread.app.sync

import io.lanread.app.data.SourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2-5：撤销也必须是「可传播的事实」。
 *
 * 早期实现撤销墓碑的方式是把本机条目删掉。问题是删除记录还有一份在云端、
 * 还有若干份在别的设备上 —— 本机忘了，别人记得，下一轮同步就会把东西再删一次。
 * 于是「用户明明点了保留」和「书/书源还是消失」会交替出现，且**每台设备表现不同**。
 *
 * 这组测试守四件事：
 * 1. 恢复记录能盖过更早的删除，且不再压制；
 * 2. 之后再删除（更晚）仍然删得掉 —— 撤销不是永久豁免；
 * 3. 编解码能往返，旧版本写的墓碑（没有这个字段）解码后仍是「删除」；
 * 4. 书源重加的自动恢复只认本机自己写的墓碑，别台设备的删除照样生效
 *    （否则「A 删了」永远管不住「B 从没同步过」）。
 */
class TombstoneRestoreTest {

    // ---------- 恢复记录本身 ----------

    @Test
    fun `恢复记录不再压制实体`() {
        val set = tombstonesOf(delete("book", "1|http://book/书A", at = 1_000L))
            .restoreBooks(listOf("1|http://book/书A"), at = 2_000L, device = "phone")

        val t = set.tombstoneOf(TombstoneKind.BOOK, "1|http://book/书A")
        assertNotNull(t)
        assertTrue(t!!.restored)
        assertEquals(2_000L, t.deletedAt)
        assertEquals("phone", t.device)
        assertFalse(TombstoneRules.isBookDeleted(set, book(1, "书A")))
        // 条目仍在：它是「这里发生过一次恢复」的凭据，删掉就没法传播了
        assertEquals(1, set.size)
        assertEquals(0, set.activeDeleteCount)
    }

    @Test
    fun `恢复时间严格晚于原删除`() {
        val set = tombstonesOf(delete("book", "k", at = 9_000L))
            .restoreBooks(listOf("k"), at = 5_000L)

        // 传进来的 now 比原删除还早（时钟回拨/别台设备时间快）：必须自己往上顶 1ms，
        // 否则 LWW 会判原始删除更新，恢复白做
        assertEquals(9_001L, set.tombstoneOf(TombstoneKind.BOOK, "k")!!.deletedAt)
    }

    @Test
    fun `更晚的再次删除会盖过恢复`() {
        val restored = tombstonesOf(delete("book", "k", at = 1_000L))
            .restoreBooks(listOf("k"), at = 2_000L)
        val again = restored.add(delete("book", "k", at = 3_000L))

        val t = again.tombstoneOf(TombstoneKind.BOOK, "k")
        assertNotNull(t)
        assertFalse(t!!.restored)
        assertEquals(3_000L, t.deletedAt)
        assertTrue(again.suppresses(TombstoneKind.BOOK, "k", resurrectedAt = 0L))
    }

    @Test
    fun `同一时刻恢复胜出`() {
        val restored = tombstonesOf(delete("book", "k", at = 2_000L).copy(restored = true))
        val merged = restored.merge(tombstonesOf(delete("book", "k", at = 2_000L)))

        // 时钟精度有限时宁可保留内容，也不能把用户的东西删掉
        assertTrue(merged.tombstoneOf(TombstoneKind.BOOK, "k")!!.restored)
        assertEquals(restored, merged.merge(tombstonesOf(delete("book", "k", at = 2_000L))))
    }

    @Test
    fun `已经恢复过的条目不会重复处理`() {
        val set = tombstonesOf(delete("book", "k", at = 1_000L))
            .restoreBooks(listOf("k"), at = 2_000L)
        // 返回自身 = 调用方不必写盘（每轮同步都白写一次文件是实打实的耗电）
        assertSame(set, set.restoreBooks(listOf("k"), at = 3_000L))
    }

    @Test
    fun `恢复记录能编解码往返`() {
        val set = tombstonesOf(delete("book", "k", at = 1_000L))
            .restoreBooks(listOf("k"), at = 2_000L, device = "pad")
        val decoded = TombstoneCodec.decode(TombstoneCodec.encode(TombstonesPart(items = set.items)))

        assertEquals(set, decoded)
        assertTrue(decoded.tombstoneOf(TombstoneKind.BOOK, "k")!!.restored)
    }

    @Test
    fun `旧版本写的墓碑解码后仍然是删除`() {
        // 没有 restored 字段的 JSON —— 这正是 v0.4.62 及以前上传到网盘的样子
        val json = """
            {"app":"${BackupLayout.APP_NAME}","schema":${BackupMerger.SUPPORTED_SCHEMA},
             "kind":"tombstones",
             "items":[{"kind":"book","key":"k","deletedAt":1000,"device":"old","label":"书A"}]}
        """.trimIndent()
        val decoded = TombstoneCodec.decode(json.toByteArray(Charsets.UTF_8))

        val t = decoded.tombstoneOf(TombstoneKind.BOOK, "k")
        assertNotNull(t)
        assertFalse(t!!.restored)
        assertTrue(decoded.suppresses(TombstoneKind.BOOK, "k", resurrectedAt = 0L))
    }

    @Test
    fun `恢复记录同样会随 TTL 过期`() {
        val set = tombstonesOf(delete("book", "k", at = 1_000L))
            .restoreBooks(listOf("k"), at = 2_000L)

        // 恢复也要留在 TTL 内，否则一台离线很久的设备只看到「原来的删除」，
        // 上线后又把东西删一次
        assertEquals(1, set.prune(2_000L + TombstonePolicy.TTL_MILLIS).size)
        assertTrue(set.prune(2_000L + TombstonePolicy.TTL_MILLIS + 1).isEmpty)
    }

    // ---------- 书源重加的自动恢复 ----------

    @Test
    fun `本机删过的书源被加回来后自动恢复`() {
        val set = tombstonesOf(sourceTombstone("http://s/a", at = 1_000L, device = "phone"))

        val hits = SourceResurrectGuard.detect(sources("http://s/a"), set, device = "phone")

        assertEquals(setOf("http://s/a"), hits)
        // 真正落地后：源活着，且云端能看到这条恢复
        val after = set.restoreSources(hits, at = 2_000L, device = "phone")
        assertFalse(TombstoneRules.isSourceDeleted(after, "http://s/a"))
        assertTrue(after.tombstoneOf(TombstoneKind.SOURCE, "http://s/a")!!.restored)
    }

    @Test
    fun `别台设备的删除不会被本机自动撤销`() {
        val set = tombstonesOf(sourceTombstone("http://s/a", at = 1_000L, device = "pad"))

        // 本机只是「碰巧还留着这个源」（比如很久没同步过）。自动站在这边
        // 等于让别台的删除永远不生效，所以这里必须交给用户，而不是替用户决定
        assertTrue(SourceResurrectGuard.detect(sources("http://s/a"), set, device = "phone").isEmpty())
        assertTrue(TombstoneRules.isSourceDeleted(set, "http://s/a"))
    }

    @Test
    fun `设备标识为空或墓碑无主时不猜`() {
        val anonymous = tombstonesOf(sourceTombstone("http://s/a", at = 1_000L, device = ""))
        assertTrue(SourceResurrectGuard.detect(sources("http://s/a"), anonymous, device = "phone").isEmpty())
        // 本机 Ident 也拿不到时（理论上不该发生），宁可不恢复
        assertTrue(SourceResurrectGuard.detect(sources("http://s/a"), anonymous, device = "").isEmpty())
    }

    @Test
    fun `本地没有这个书源时不做任何恢复`() {
        val set = tombstonesOf(sourceTombstone("http://s/a", at = 1_000L, device = "phone"))
        assertTrue(SourceResurrectGuard.detect(sources("http://s/b"), set, device = "phone").isEmpty())
        assertTrue(SourceResurrectGuard.detect(emptyList(), set, device = "phone").isEmpty())
    }

    @Test
    fun `已恢复的书源不会再次命中`() {
        val set = tombstonesOf(sourceTombstone("http://s/a", at = 1_000L, device = "phone"))
            .restoreSources(listOf("http://s/a"), at = 2_000L, device = "phone")
        assertTrue(SourceResurrectGuard.detect(sources("http://s/a"), set, device = "phone").isEmpty())
    }

    // ---------- fixtures ----------

    private fun sources(vararg urls: String): List<SourceEntity> =
        urls.map { SourceEntity(name = it, url = it, json = "{}") }

    private fun delete(kind: String, key: String, at: Long) = Tombstone(
        kind = kind,
        key = key,
        deletedAt = at,
        device = "phone",
    )

    private fun sourceTombstone(url: String, at: Long, device: String) = Tombstone(
        kind = TombstoneKind.SOURCE,
        key = TombstoneRules.sourceKey(url),
        deletedAt = at,
        device = device,
        label = url,
    )

    private fun tombstonesOf(vararg items: Tombstone): TombstoneSet = TombstoneSet.of(items.toList())

    private fun book(id: Long, title: String) = io.lanread.app.data.BookEntity(
        id = id,
        title = title,
        type = 1,
        uri = "http://book/$title",
        addedAt = 0,
    )
}
