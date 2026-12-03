package io.lanread.app.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubParserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeFile(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeFileBytes(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    internal fun buildEpub(out: File, withNav: Boolean, withCover: Boolean, spinedir: String = "") {
        ZipOutputStream(out.outputStream()).use { zip ->
            writeFile(zip, "mimetype", "application/epub+zip")
            writeFile(
                zip, "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>""".trimIndent()
            )
            val navItem = if (withNav)
                """<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>"""
            else ""
            val coverManifest = if (withCover)
                """<item id="cover-image" href="cover.jpg" media-type="image/jpeg" properties="cover-image"/>"""
            else ""
            val coverMeta = if (withCover) """<meta name="cover" content="cover-image"/>""" else ""
            val dirPrefix = if (spinedir.isEmpty()) "" else "$spinedir/"
            writeFile(
                zip, "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Test Book</dc:title>
                    <dc:creator>Test Author</dc:creator>
                    $coverMeta
                  </metadata>
                  <manifest>
                    <item id="c1" href="${dirPrefix}c1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="${dirPrefix}c2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c3" href="${dirPrefix}c3.xhtml" media-type="application/xhtml+xml"/>
                    $navItem
                    $coverManifest
                  </manifest>
                  <spine>
                    <itemref idref="c1"/>
                    <itemref idref="c2"/>
                    <itemref idref="c3"/>
                  </spine>
                </package>""".trimIndent()
            )
            writeFile(
                zip, "OEBPS/nav.xhtml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <body><nav epub:type="toc">
                  <ol>
                    <li><a href="c1.xhtml">First Chapter</a></li>
                    <li><a href="sub/../c2.xhtml">Second Chapter</a></li>
                    <li><a href="c3.xhtml#frag">Third Chapter</a></li>
                  </ol>
                </nav></body></html>""".trimIndent()
            )
            writeFile(
                zip, "OEBPS/" + (if (spinedir.isEmpty()) "" else "$spinedir/") + "c1.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><head><meta charset="utf-8"/></head>
                <body><h1>First Chapter</h1><p>Alpha text.</p><p>Beta text.</p></body></html>""".trimIndent()
            )
            writeFile(
                zip, "OEBPS/" + (if (spinedir.isEmpty()) "" else "$spinedir/") + "c2.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Second Chapter</title></head>
                <body><h2>Second Chapter</h2><p>Gamma text.</p></body></html>""".trimIndent()
            )
            writeFile(
                zip, "OEBPS/" + (if (spinedir.isEmpty()) "" else "$spinedir/") + "c3.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><head><meta charset="utf-8"/></head>
                <body><div><p>Delta text.</p></div></body></html>""".trimIndent()
            )
            if (withCover) {
                writeFileBytes(zip, "OEBPS/cover.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02))
            }
        }
    }

    private fun chaptersOf(text: String): List<String> =
        text.split("\n\n\n").filter { it.isNotBlank() }.map { it.trim() }

    @Test
    fun `parses spine order toc titles and text`() {
        val epub = tmp.newFile("book.epub")
        buildEpub(epub, withNav = true, withCover = true)
        val outFile = File(tmp.root, "out.txt")
        val result = EpubParser.parse(epub, outFile, null)
        assertEquals("Test Book", result.title)
        assertEquals("Test Author", result.author)
        assertEquals(3, result.chapterCount)
        val chapters = chaptersOf(outFile.readText())
        assertEquals(3, chapters.size)
        assertTrue(chapters[0].startsWith("First Chapter"))
        assertTrue(chapters[0].contains("Alpha text."))
        assertTrue(chapters[0].contains("Beta text."))
        assertTrue(chapters[1].startsWith("Second Chapter"))
        assertTrue(chapters[2].startsWith("Third Chapter"))
        assertTrue(chapters[2].contains("Delta text."))
    }

    @Test
    fun `extracts cover bytes`() {
        val epub = tmp.newFile("book.epub")
        buildEpub(epub, withNav = true, withCover = true)
        val coverDir = tmp.newFolder("covers")
        val result = EpubParser.parse(epub, File(tmp.root, "out.txt"), coverDir)
        assertNotNull(result.coverPath)
        val cover = File(result.coverPath!!)
        assertTrue(cover.exists())
        assertEquals(4, cover.length())
    }

    @Test
    fun `no cover yields null path`() {
        val epub = tmp.newFile("book.epub")
        buildEpub(epub, withNav = true, withCover = false)
        val result = EpubParser.parse(epub, File(tmp.root, "out.txt"), null)
        assertEquals(null, result.coverPath)
    }

    @Test
    fun `falls back to spine headings without nav`() {
        val epub = tmp.newFile("book.epub")
        buildEpub(epub, withNav = false, withCover = false)
        val outFile = File(tmp.root, "out.txt")
        val result = EpubParser.parse(epub, outFile, null)
        assertEquals(3, result.chapterCount)
        val chapters = chaptersOf(outFile.readText())
        assertTrue(chapters[0].startsWith("First Chapter")) // h1 heading
        assertTrue(chapters[1].startsWith("Second Chapter")) // h2 heading
        assertTrue(chapters[2].startsWith("Delta text."))    // short first line becomes title
    }

    @Test
    fun `handles subdir opf hrefs`() {
        val epub = tmp.newFile("book.epub")
        buildEpub(epub, withNav = false, withCover = false, spinedir = "text")
        val result = EpubParser.parse(epub, File(tmp.root, "out.txt"), null)
        assertEquals(3, result.chapterCount)
        assertTrue(File(tmp.root, "out.txt").readText().contains("Gamma text."))
    }

    @Test
    fun `invalid container throws`() {
        val epub = tmp.newFile("bad.epub")
        ZipOutputStream(epub.outputStream()).use { zip -> writeFile(zip, "junk.txt", "x") }
        try {
            EpubParser.parse(epub, File(tmp.root, "out.txt"), null)
            throw AssertionError("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
