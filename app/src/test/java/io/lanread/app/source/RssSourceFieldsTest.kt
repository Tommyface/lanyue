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
    fun `cacheFirst declared reports unsupported note`() {
        val src = RssSource(cacheFirst = true)
        assertTrue(src.unsupportedCapabilities().any { it.startsWith("cacheFirst") })
    }

    @Test
    fun `cacheFirst absent or false has no note`() {
        assertTrue(RssSource().unsupportedCapabilities().isEmpty())
        assertTrue(RssSource(cacheFirst = false).unsupportedCapabilities().isEmpty())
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
