package io.lanread.app.source

import io.lanread.app.source.RssRepository.Companion.htmlBase
import io.lanread.app.source.RssRepository.Companion.resolveNextPageUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.4.66（T-26）：ruleNextPage / loadWithBaseUrl / cacheFirst 字段接通的最小回归。
 */
class RssSourceFieldsTest {

    private val page = "https://a.example.com/list/index.html?page=2"

    @Test
    fun `cacheFirst is supported and not reported as unsupported`() {
        val src = RssSource(cacheFirst = true)
        assertTrue(src.unsupportedCapabilities().none { it.startsWith("cacheFirst") })
    }

    @Test
    fun `cacheFirst absent or false has no note`() {
        assertTrue(RssSource().unsupportedCapabilities().isEmpty())
        assertTrue(RssSource(cacheFirst = false).unsupportedCapabilities().isEmpty())
    }

    @Test
    fun `rss page json roundtrip keeps cache payload fields`() {
        val original = RssRepository.RssPage(
            articles = listOf(
                RssRepository.Article(
                    title = "标题", link = "https://a.example.com/p/1",
                    pubDate = "2026-12-09", html = "<p>正文</p>",
                    baseUrl = "https://a.example.com/list/"
                )
            ),
            nextPageUrl = "https://a.example.com/list?page=2",
            pageUrl = "https://a.example.com/list?page=1"
        )
        val json = RssSourceParser.json.encodeToString(
            RssRepository.RssPage.serializer(), original
        )
        val back = RssSourceParser.json.decodeFromString(
            RssRepository.RssPage.serializer(), json
        )
        assertEquals(original, back)
        assertEquals(false, back.fromCache)
    }

    @Test
    fun `cache ttl and keep limits are stable`() {
        assertEquals(12L * 60 * 60 * 1000, RssRepository.CACHE_TTL_MS)
        assertEquals(20, RssRepository.CACHE_KEEP_PAGES)
    }

    @Test
    fun `htmlBase only when loadWithBaseUrl is true and url is http`() {
        assertEquals(page, htmlBase(true, page))
        assertNull(htmlBase(false, page))
        assertNull(htmlBase(null, page))
        assertNull(htmlBase(true, "about:blank"))
    }

    @Test
    fun `absolute next url on same host is accepted`() {
        val next = resolveNextPageUrl(
            "https://a.example.com/list/index.html?page=3",
            page,
            RssSource(sourceUrl = "https://a.example.com")
        )
        assertEquals("https://a.example.com/list/index.html?page=3", next)
    }

    @Test
    fun `relative next url resolves against current page path`() {
        val next = resolveNextPageUrl("../page3.html", page, RssSource(sourceUrl = "https://a.example.com"))
        assertEquals("https://a.example.com/page3.html", next)
    }

    @Test
    fun `cross host next url is rejected`() {
        assertNull(
            resolveNextPageUrl(
                "https://evil.example.net/list?page=3",
                page,
                RssSource(sourceUrl = "https://a.example.com")
            )
        )
    }

    @Test
    fun `mirror host declared in source jsLib is accepted`() {
        val src = RssSource(
            sourceUrl = "https://a.example.com",
            jsLib = "var mirrors=['https://m2.example.org'];"
        )
        assertEquals(
            "https://m2.example.org/list?page=3",
            resolveNextPageUrl("https://m2.example.org/list?page=3", page, src)
        )
    }

    @Test
    fun `private and loopback literal hosts are rejected`() {
        val src = RssSource(sourceUrl = "http://192.168.1.10")
        assertNull(resolveNextPageUrl("http://127.0.0.1/x", page, src))
        assertNull(resolveNextPageUrl("http://192.168.1.10/x", page, src))
        assertNull(resolveNextPageUrl("http://10.0.0.5/x", page, src))
        assertNull(resolveNextPageUrl("http://localhost/x", page, src))
    }

    @Test
    fun `same page url means last page`() {
        assertNull(resolveNextPageUrl(page, page, RssSource()))
    }

    @Test
    fun `blank rule means last page`() {
        assertNull(resolveNextPageUrl("", page, RssSource()))
        assertNull(resolveNextPageUrl(null, page, RssSource()))
    }
}
