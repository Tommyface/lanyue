package io.lanread.app.source

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Minimal EPUB 2/3 parser for local import.
 *
 * Flow: zip -> META-INF/container.xml -> OPF -> manifest + spine -> per-chapter
 * HTML streamed through jsoup (charset auto-detected per document, honoring the
 * declared meta charset). TOC titles come from EPUB3 nav or EPUB2 NCX when
 * available, otherwise fall back to spine order with per-file headings.
 *
 * The normalized plain text is written to [outFile] chapter by chapter (one
 * chapter open at a time in memory), so large EPUBs are processed without
 * holding the whole book in RAM. Chapter titles are written as separator lines
 * so the resulting file behaves exactly like an imported local TXT book.
 */
object EpubParser {

    private const val CONTAINER_PATH = "META-INF/container.xml"
    private const val CHAPTER_GAP = "\n\n\n"
    private const val FALLBACK_TITLE_PREFIX = "Chapter "

    /** Result of one import pass. [coverPath] is null when the EPUB has no cover image. */
    data class Result(
        val title: String,
        val author: String,
        val chapterCount: Int,
        val charCount: Long,
        val coverPath: String?
    )

    private class ManifestItem(
        val id: String,
        val href: String,
        val mediaType: String,
        val properties: String
    )

    private data class TocEntry(val href: String, val title: String)

    fun parse(
        epubFile: File,
        outFile: File,
        coverDir: File?,
        /** Optional per-chapter sink: (chapterIdx, title, chapterText). Called in spine order. */
        onChapter: ((Int, String, String) -> Unit)? = null
    ): Result {
        ZipFile(epubFile).use { zip ->
            val opfPath = containerOpfPath(zip)
                ?: throw IllegalArgumentException("META-INF/container.xml missing or invalid")
            val opfDir = opfPath.substringBeforeLast('/', "")
            val doc = parseXml(zip, opfPath)

            val title = doc.selectFirst("metadata > title, metadata > dc|title")?.text()?.trim() ?: ""
            val author = doc.selectFirst("metadata > creator, metadata > dc|creator")?.text()?.trim() ?: ""

            val items = HashMap<String, ManifestItem>()
            for (item in doc.select("manifest > item")) {
                val id = item.attr("id")
                if (id.isNotEmpty()) {
                    items[id] = ManifestItem(
                        id = id,
                        href = item.attr("href"),
                        mediaType = item.attr("media-type"),
                        properties = item.attr("properties")
                    )
                }
            }

            val spineIds = ArrayList<String>()
            var tocNcxId: String? = null
            val spine = doc.selectFirst("spine")
            if (spine != null) {
                if (spine.hasAttr("toc")) tocNcxId = spine.attr("toc")
                for (ref in spine.select("itemref")) {
                    val idref = ref.attr("idref")
                    if (items.containsKey(idref)) spineIds.add(idref)
                }
            }

            val toc = loadToc(zip, opfDir, items, tocNcxId, spineIds)

            // Cover: EPUB3 cover-image property, then meta[name=cover], then first image.
            val coverBytes = extractCover(zip, opfDir, doc, items)

            var coverPath: String? = null
            if (coverBytes != null && coverDir != null) {
                coverDir.mkdirs()
                val coverFile = File.createTempFile("cover_", ".img", coverDir)
                coverFile.writeBytes(coverBytes)
                coverPath = coverFile.absolutePath
            }

            var charCount = 0L
            var chapterCount = 0
            BufferedWriter(OutputStreamWriter(outFile.outputStream(), Charsets.UTF_8)).use { out ->
                for ((index, idref) in spineIds.withIndex()) {
                    val item = items[idref] ?: continue
                    if (!isHtml(item.mediaType)) continue
                    val href = resolveHref(opfDir, item.href) ?: continue
                    val entry = findEntry(zip, href) ?: continue
                    val text = readChapterText(zip, entry)
                    if (text.isBlank()) continue
                    val chapterTitle = toc.byHref(stripFragment(resolveHref(opfDir, item.href) ?: item.href))
                        ?: headingOf(text)
                        ?: (FALLBACK_TITLE_PREFIX + (index + 1))
                    if (chapterCount > 0) out.write(CHAPTER_GAP)
                    // Avoid duplicating the chapter title when the chapter text
                    // already starts with the same heading line.
                    if (headingOf(text)?.equals(chapterTitle, ignoreCase = true) == true) {
                        out.write(text)
                    } else {
                        out.write(chapterTitle)
                        out.write("\n\n")
                        out.write(text)
                    }
                    charCount += text.length.toLong() + chapterTitle.length
                    onChapter?.invoke(chapterCount, chapterTitle, text)
                    chapterCount++
                }
            }
            return Result(
                title = title,
                author = author,
                chapterCount = chapterCount,
                charCount = charCount,
                coverPath = coverPath
            )
        }
    }

    // ---------------- container.xml ----------------

    private fun containerOpfPath(zip: ZipFile): String? {
        val entry = zip.getEntry(CONTAINER_PATH) ?: return null
        val doc = Jsoup.parse(zip.getInputStream(entry), null, "")
        for (el in doc.select("rootfile")) {
            val type = el.attr("media-type")
            if (type.isEmpty() || type == "application/oebps-package+xml") {
                val path = el.attr("full-path")
                if (path.isNotEmpty()) return path
            }
        }
        return null
    }

    private fun parseXml(zip: ZipFile, path: String): Document {
        val entry = findEntry(zip, path)
            ?: throw IllegalArgumentException("EPUB entry not found: $path")
        return Jsoup.parse(zip.getInputStream(entry), null, "")
    }

    // ---------------- TOC (nav / NCX) ----------------

    private class Toc(val entries: List<TocEntry>) {
        private val byHrefMap = HashMap<String, String>()
        init {
            for (e in entries) {
                val key = normalizePath(stripFragment(e.href))
                if (!byHrefMap.containsKey(key)) byHrefMap[key] = e.title
            }
        }

        fun byHref(href: String): String? = byHrefMap[normalizePath(href)]
    }

    private val emptyToc = Toc(emptyList())

    private fun loadToc(
        zip: ZipFile,
        opfDir: String,
        items: Map<String, ManifestItem>,
        tocNcxId: String?,
        spineIds: List<String>
    ): Toc {
        // EPUB3: manifest item with properties containing "nav" (usually not in spine).
        for (item in items.values) {
            if (!isHtml(item.mediaType) || !item.properties.split(Regex("\\s+")).contains("nav")) continue
                val href = resolveHref(opfDir, item.href) ?: continue
                val entry = findEntry(zip, href) ?: continue
                val parsed = parseNav(zip, entry, opfDir, href)
                if (parsed.entries.isNotEmpty()) return parsed
        }
        // EPUB2: NCX via spine@toc or manifest media-type.
        val ncxIds = buildList {
            tocNcxId?.let { add(it) }
            for ((_, item) in items) {
                if (item.mediaType == "application/x-dtbncx+xml") add(item.id)
            }
        }
        for (id in ncxIds) {
            val item = items[id] ?: continue
            val href = resolveHref(opfDir, item.href) ?: continue
            val entry = findEntry(zip, href) ?: continue
            val parsed = parseNcx(zip, entry, opfDir)
            if (parsed.entries.isNotEmpty()) return parsed
        }
        return emptyToc
    }

    private fun parseNav(zip: ZipFile, entry: ZipEntry, opfDir: String, navHref: String): Toc {
        val doc = Jsoup.parse(zip.getInputStream(entry), null, "")
        val entries = ArrayList<TocEntry>()
        // Prefer the nav marked epub:type=toc; otherwise the first <nav>.
        val nav = doc.selectFirst("nav[*|type~=toc]") ?: doc.selectFirst("nav") ?: return emptyToc
        for (a in nav.select("a[href]")) {
            val raw = a.attr("href")
            val title = a.text().trim()
            if (raw.isEmpty() || title.isEmpty()) continue
            entries.add(TocEntry(resolveHref(dirname(navHref), raw) ?: raw, title))
        }
        return Toc(entries)
    }

    private fun parseNcx(zip: ZipFile, entry: ZipEntry, opfDir: String): Toc {
        val doc = Jsoup.parse(zip.getInputStream(entry), null, "")
        val entries = ArrayList<TocEntry>()
        for (point in doc.select("navPoint")) {
            val label = point.selectFirst("navLabel > text")?.text()?.trim() ?: continue
            val src = point.selectFirst("content")?.attr("src") ?: continue
            if (label.isEmpty() || src.isEmpty()) continue
            entries.add(TocEntry(resolveHref(opfDir, src) ?: src, label))
        }
        return Toc(entries)
    }

    // ---------------- chapter extraction ----------------

    private fun isHtml(mediaType: String): Boolean =
        mediaType == "application/xhtml+xml" || mediaType == "text/html"

    private fun readChapterText(zip: ZipFile, entry: ZipEntry): String {
        val doc = Jsoup.parse(zip.getInputStream(entry), null, "")
        val body = doc.body() ?: return ""
        val blocks = body.select(
            "p, h1, h2, h3, h4, h5, h6, li, blockquote, td, pre"
        )
        val sb = StringBuilder()
        val seen = HashSet<Element>()
        if (blocks.isEmpty()) {
            sb.append(body.text().trim())
        } else {
            // Nested blocks (div > p) would duplicate text; keep the innermost
            // block that actually carries text content.
            for (el in blocks) {
                if (el.children().select("p, h1, h2, h3, h4, h5, h6, li, blockquote, td, pre").isNotEmpty()) continue
                if (!seen.add(el)) continue
                val t = el.text().trim()
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    sb.append(t)
                }
            }
        }
        return sb.toString()
    }

    private fun headingOf(text: String): String? {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
        val t = first.trim()
        return if (t.length <= 60) t else null
    }

    // ---------------- cover ----------------

    private fun extractCover(
        zip: ZipFile,
        opfDir: String,
        opf: Document,
        items: Map<String, ManifestItem>
    ): ByteArray? {
        val candidates = ArrayList<String>()
        for (item in items.values) {
            if (item.properties.split(Regex("\\s+")).contains("cover-image")) {
                candidates.add(item.id)
            }
        }
        if (candidates.isEmpty()) {
            for (meta in opf.select("metadata > meta[name=cover], metadata > meta[name=Cover]")) {
                val id = meta.attr("content")
                if (items.containsKey(id)) candidates.add(id)
            }
        }
        if (candidates.isEmpty()) {
            for (item in items.values) {
                if (item.mediaType.startsWith("image/")) candidates.add(item.id)
            }
        }
        for (id in candidates) {
            val item = items[id] ?: continue
            val href = resolveHref(opfDir, item.href) ?: continue
            val entry = findEntry(zip, href) ?: continue
            return zip.getInputStream(entry).use { it.readBytes() }
        }
        return null
    }

    // ---------------- path helpers ----------------

    private fun dirname(path: String): String = path.substringBeforeLast('/', "")

    private fun resolveHref(baseDir: String, href: String): String? {
        val decoded = urlDecode(href.trim())
        if (decoded.isEmpty() || decoded.startsWith("http://") || decoded.startsWith("https://")) return null
        val stripped = stripFragment(decoded)
        if (stripped.isEmpty()) return null
        return if (baseDir.isEmpty()) stripped else "$baseDir/$stripped"
    }

    /** Zip lookups are exact-match on entry name; try raw, decoded and case-insensitive. */
    private fun findEntry(zip: ZipFile, path: String): ZipEntry? {
        val p = normalizePath(path)
        zip.getEntry(p)?.let { return it }
        // Case-insensitive fallback (some tools emit divergent entry casing).
        val lower = HashMap<String, ZipEntry>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            lower.putIfAbsent(normalizePath(e.name).lowercase(), e)
        }
        return lower[p.lowercase()]
    }

    private fun normalizePath(path: String): String {
        val parts = ArrayList<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun stripFragment(href: String): String = href.substringBefore('#')

    private fun urlDecode(s: String): String = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }
}
