package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 增量基线 v3 的编解码测试。
 *
 * v3 只比 v2 多了一样东西：**上次同步时库里有哪本书 / 哪个书源**。
 * 这一样东西是删除传播的前提，也是最危险的一处兼容点 ——
 * 老基线（v2）里没有键集，如果读成「空键集」，升级后第一次同步就会把整个书架
 * 判成「全被删了」，一路推到云端。所以这里专门把兼容行为钉死。
 */
class IncrementalBaselineTest {

    @Test
    fun `v3 往返不丢键集`() {
        val original = IncrementalBaseline(
            manifestEtag = "etag-1",
            manifestHash = "a1b2c3d4",
            files = mapOf("data/groups.json" to "1111", "data/books/0003.json" to "2222"),
            syncedAt = 1_765_000_000_000L,
            // 编码时按字典序落盘，这里也按同一顺序写，好直接比对整对象
            bookKeys = listOf("1|http://book/乙", "1|http://book/甲"),
            sourceKeys = listOf("http://source/1"),
            entityKeysKnown = true,
        )

        val decoded = IncrementalBaselineCodec.decode(IncrementalBaselineCodec.encode(original))

        assertEquals(original, decoded)
        assertTrue(decoded!!.entityKeysKnown)
    }

    @Test
    fun `键里的等号与百分号不会破坏行格式`() {
        val key = "1|http://book/search?a=1&b=%E4%B8%AD"
        val text = IncrementalBaselineCodec.encode(
            IncrementalBaseline(
                manifestHash = "x",
                bookKeys = listOf(key),
                entityKeysKnown = true,
            ),
        )

        // 明文会撞上 file: 行的最后一个等号切分逻辑，所以必须编码
        assertFalse(text.contains("a=1&b="))
        assertEquals(listOf(key), IncrementalBaselineCodec.decode(text)!!.bookKeys)
    }

    @Test
    fun `v2 老基线读成不知道键集`() {
        val legacy = buildString {
            append("v2\n")
            append("etag=").append("etag-1").append('\n')
            append("mhash=").append("a1b2c3d4").append('\n')
            append("syncedAt=1765000000000\n")
            append("file:data/books/0003.json=2222\n")
        }

        val decoded = IncrementalBaselineCodec.decode(legacy)!!

        assertFalse("老基线不能声称自己知道键集", decoded.entityKeysKnown)
        assertTrue(decoded.bookKeys.isEmpty())
        assertEquals(mapOf("data/books/0003.json" to "2222"), decoded.files)
        assertEquals("etag-1", decoded.manifestEtag)
    }

    @Test
    fun `空书架是合法状态且与老基线可区分`() {
        val empty = IncrementalBaseline(manifestHash = "x", entityKeysKnown = true)
        val decoded = IncrementalBaselineCodec.decode(IncrementalBaselineCodec.encode(empty))!!

        assertTrue(decoded.bookKeys.isEmpty())
        assertTrue("空书架的 keys=1 必须保留", decoded.entityKeysKnown)
    }

    @Test
    fun `显式写 keys=0 时不被当成知道键集`() {
        val text = "v3\netag=\nmhash=abcd\nsyncedAt=1\nkeys=0\n"
        assertFalse(IncrementalBaselineCodec.decode(text)!!.entityKeysKnown)
    }

    @Test
    fun `没有清单哈希的基线视为从未同步`() {
        assertNull(IncrementalBaselineCodec.decode("v3\netag=x\nsyncedAt=1\n"))
        assertNull(IncrementalBaselineCodec.decode("v3\n"))
    }

    @Test
    fun `键集解码后保持升序`() {
        val decoded = IncrementalBaselineCodec.decode(
            IncrementalBaselineCodec.encode(
                IncrementalBaseline(
                    manifestHash = "x",
                    bookKeys = listOf("b", "a", "c"),
                    sourceKeys = listOf("http://2", "http://1"),
                    entityKeysKnown = true,
                ),
            ),
        )!!
        assertEquals(listOf("a", "b", "c"), decoded.bookKeys)
        assertEquals(listOf("http://1", "http://2"), decoded.sourceKeys)
    }
}
