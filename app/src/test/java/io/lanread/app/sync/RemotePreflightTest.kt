package io.lanread.app.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L1-3 预检规则测试。
 *
 * 这里守的是三条容易写反的判断：
 * 1. **只有别人的 manifest 才阻断** —— 目录里有一堆无关文件只是「脏」，不是「危险」，
 *    拦下来会让用户在网盘根目录上永远同步不了；
 * 2. **已经有澜阅数据时不许劝人换目录** —— 换了等于备份消失；
 * 3. **列不了目录不等于目录是空的** —— 降级到文件名探测，探测不到就说不知道。
 */
class RemotePreflightTest {

    private val baseUrl = "https://dav.example.com/remote.php/dav/files/u1"

    /** 内存版远端：[entries] 为 null 表示服务端不支持 PROPFIND。 */
    private class FakeRemote(
        private val entries: List<String>?,
        private val files: Map<String, ByteArray> = emptyMap(),
    ) : PreflightRemote {
        override fun list(path: String): List<String>? = entries
        override fun read(path: String): ByteArray? = files[path]
    }

    private fun lanReadManifest(): ByteArray =
        BackupManifestCodec.encode(BackupManifest(books = 3))

    private fun foreignManifest(): ByteArray =
        """{"app":"SomeoneElse","format":2,"files":[]}""".toByteArray(Charsets.UTF_8)

    private fun check(entries: List<String>?, files: Map<String, ByteArray> = emptyMap()): PreflightReport =
        WebDavPreflight.check(baseUrl, FakeRemote(entries, files))

    // ---------- 空目录 / 自己的目录 ----------

    @Test
    fun `空目录可以直接用`() {
        val report = check(emptyList())
        assertEquals(PreflightLevel.EMPTY, report.level)
        assertFalse(report.blocking)
        assertFalse(report.shouldSuggestSubdir)
    }

    @Test
    fun `目录里是澜阅自己的备份时判定就绪`() {
        val report = check(
            listOf("manifest.json", "data", "data/groups.json"),
            mapOf("manifest.json" to lanReadManifest()),
        )
        assertEquals(PreflightLevel.READY, report.level)
        assertFalse(report.blocking)
        assertFalse(report.shouldSuggestSubdir)
    }

    @Test
    fun `只有旧版整库文件也判定就绪`() {
        val report = check(listOf("lanread-backup.json"))
        assertEquals(PreflightLevel.READY, report.level)
        assertTrue(report.message.contains("旧版"))
    }

    @Test
    fun `上次同步中断只剩 data 目录时不阻断也不劝换目录`() {
        // 首传在写 manifest 前失败：data/ 已经建了一半
        val report = check(listOf("data", "data/books/0000.json"))
        assertEquals(PreflightLevel.READY, report.level)
        assertFalse(report.blocking)
        assertFalse(report.shouldSuggestSubdir)
    }

    // ---------- 别人的目录 ----------

    @Test
    fun `别人的 manifest 必须阻断`() {
        val report = check(
            listOf("manifest.json", "data/groups.json", "我的照片"),
            mapOf("manifest.json" to foreignManifest()),
        )
        assertEquals(PreflightLevel.FOREIGN_LAYOUT, report.level)
        assertTrue(report.blocking)
        assertTrue(report.message.contains("SomeoneElse"))
        assertTrue(report.message.contains("$baseUrl/LanRead"))
    }

    @Test
    fun `manifest 内容损坏按非澜阅处理`() {
        val report = check(
            listOf("manifest.json"),
            mapOf("manifest.json" to "not json at all".toByteArray()),
        )
        assertEquals(PreflightLevel.FOREIGN_LAYOUT, report.level)
        assertTrue(report.blocking)
    }

    @Test
    fun `列得出 manifest 却读不到时既不就绪也不阻断`() {
        // 另一台设备正好在两秒之间删了清单
        val report = check(listOf("manifest.json", "data/groups.json"))
        assertEquals(PreflightLevel.UNKNOWN, report.level)
        assertFalse(report.blocking)
        assertTrue(report.message.contains("稍后重试"))
    }

    @Test
    fun `无关文件只提示不阻断`() {
        val report = check(listOf("照片", "简历.docx", "a.txt", "b.txt"))
        assertEquals(PreflightLevel.FOREIGN_FILES, report.level)
        assertFalse(report.blocking)
        assertTrue(report.shouldSuggestSubdir)
        assertEquals(4, report.entries.size)
    }

    @Test
    fun `已有澜阅数据时同目录的无关文件不触发换目录建议`() {
        val report = check(
            listOf("manifest.json", "data/groups.json", "照片"),
            mapOf("manifest.json" to lanReadManifest()),
        )
        assertEquals(PreflightLevel.READY, report.level)
        assertFalse(report.blocking)
        // 关键：此时建议换目录 = 让已有备份凭空消失
        assertFalse(report.shouldSuggestSubdir)
    }

    // ---------- 不支持列目录的退化路径 ----------

    @Test
    fun `不支持列目录但探测到别人的 manifest 时仍然阻断`() {
        val report = check(null, mapOf("manifest.json" to foreignManifest()))
        assertEquals(PreflightLevel.FOREIGN_LAYOUT, report.level)
        assertTrue(report.blocking)
    }

    @Test
    fun `不支持列目录但探测到澜阅清单时判定就绪`() {
        val report = check(null, mapOf("manifest.json" to lanReadManifest()))
        assertEquals(PreflightLevel.READY, report.level)
    }

    @Test
    fun `不支持列目录时探测不到任何东西就是未知`() {
        val report = check(null)
        assertEquals(PreflightLevel.UNKNOWN, report.level)
        assertFalse(report.blocking)
    }

    @Test
    fun `根目录且未知时提示换子目录`() {
        val rootUrl = "https://dav.example.com/"
        val report = WebDavPreflight.check(rootUrl, FakeRemote(null))
        assertEquals(PreflightLevel.UNKNOWN, report.level)
        assertTrue(report.rootSuspected)
        assertTrue(report.shouldSuggestSubdir)
        // 建议地址由 trimEnd('/') 后的地址派生，别在这里拼出双斜杠
        assertTrue(report.message.contains("${rootUrl.trimEnd('/')}/LanRead"))
    }

    // ---------- 地址推导 ----------

    @Test
    fun `建议目录由当前地址派生`() {
        assertEquals("$baseUrl/LanRead", WebDavPreflight.suggestSubdir(baseUrl))
        assertEquals("$baseUrl/LanRead", WebDavPreflight.suggestSubdir("$baseUrl/"))
    }

    @Test
    fun `已经是 LanRead 结尾时不再叠一层`() {
        val already = "$baseUrl/LanRead"
        assertEquals(already, WebDavPreflight.suggestSubdir(already))
        assertEquals(already, WebDavPreflight.suggestSubdir("$already/"))
        // 大小写不敏感：用户手打小写也不该再叠
        assertEquals("$baseUrl/lanread", WebDavPreflight.suggestSubdir("$baseUrl/lanread"))
    }

    @Test
    fun `根目录判定只看 path 是否为空`() {
        assertTrue(WebDavPreflight.looksLikeRoot("https://dav.example.com"))
        assertTrue(WebDavPreflight.looksLikeRoot("https://dav.example.com/"))
        assertFalse(WebDavPreflight.looksLikeRoot("https://dav.example.com/dav"))
        assertFalse(WebDavPreflight.looksLikeRoot(baseUrl))
    }
}

/**
 * PROPFIND 208/207 响应的解析测试。
 *
 * 真实网盘的 href 形态差异极大（绝对 URL / 相对路径 / CDATA / URL 编码 / 大小写前缀），
 * 挨个钉住，免得换一个网盘就「预检说目录是空的，同步却报 409」。
 */
class DavHrefTest {

    private val baseUrl = "https://dav.example.com/remote.php/dav/files/u1"

    @Test
    fun `解析绝对 href 并剔除目录自身`() {
        val xml = """
            <?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/remote.php/dav/files/u1/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/u1/manifest.json</d:href>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/u1/data/</d:href>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        assertEquals(listOf("manifest.json", "data"), DavHref.parse(xml, baseUrl))
    }

    @Test
    fun `支持完整 URL 形式与 URL 编码`() {
        val xml = """
            <D:multistatus xmlns:D="DAV:">
              <D:response><D:href>https://dav.example.com/remote.php/dav/files/u1/%E7%85%A7%E7%89%87/</D:href></D:response>
              <D:response><D:href>https://dav.example.com/remote.php/dav/files/u1/a+b.txt</D:href></D:response>
            </D:multistatus>
        """.trimIndent()

        assertEquals(listOf("照片", "a+b.txt"), DavHref.parse(xml, baseUrl))
    }

    @Test
    fun `支持 CDATA 与无命名空间前缀`() {
        val xml = """
            <multistatus xmlns="DAV:">
              <response><href><![CDATA[/remote.php/dav/files/u1/书库/]]></href></response>
            </multistatus>
        """.trimIndent()

        assertEquals(listOf("书库"), DavHref.parse(xml, baseUrl))
    }

    @Test
    fun `空响应不抛异常`() {
        assertEquals(emptyList<String>(), DavHref.parse("", baseUrl))
        assertEquals(emptyList<String>(), DavHref.parse("<multistatus/>", baseUrl))
    }
}
