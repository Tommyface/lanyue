package io.lanread.app.source

/**
 * v0.4.66（T-26）：ruleNextPage 求值。
 * 规则（CSS/XPath/@js）在列表页 Document 上执行；返回 null = 无下一页。
 * 失败不抛异常，按末页处理，并在 lastEmptyReason 留排障线索。
 */
internal fun nextPageUrlOf(
    src: RssSource,
    body: String,
    pageUrl: String,
    vars: Map<String, Any?>,
    bindings: Map<String, Any?>
): String? {
    val rule = src.ruleNextPage?.takeIf { it.isNotBlank() } ?: return null
    if (body.isBlank()) return null
    val raw = runCatching {
        Analyzer.getString(rule, Ctx(body), vars, src.jsLib, bindings)
    }.getOrNull()?.trim().orEmpty()
    if (raw.isBlank()) return null
    return RssRepository.resolveNextPageUrl(raw, pageUrl, src)
}

internal fun uriHost(u: String): String =
    Regex("https?://([A-Za-z0-9.-]+)").find(u)?.groupValues?.get(1) ?: ""

/** 把 URL 的 host 换成指定域名（scheme 保持原样） */
internal fun swapHost(u: String, host: String): String? {
    val m = Regex("(https?://)([A-Za-z0-9.-]+)(/.*)?").find(u) ?: return null
    return m.groupValues[1] + host + m.groupValues[3]
}

internal fun buildArticles(
    src: RssSource,
    items: List<Ctx>,
    baseUri: String,
    vars: Map<String, Any?>,
    bindings: Map<String, Any?>,
    body: String
): RssRepository.RssPage {
    // v0.4.66（T-26）：loadWithBaseUrl=true → 正文以本页实际 URL 为 base，
    // 相对图片/链接可解析；false/null 维持旧行为（base=null）。
    val pageBase = RssRepository.htmlBase(src.loadWithBaseUrl, baseUri)
    val out = ArrayList<RssRepository.Article>(items.size)
    for (item in items) {
        val title = Analyzer.getString(src.ruleTitle, item, vars, src.jsLib, bindings)?.trim() ?: ""
        if (title.isBlank()) continue
        val link = Analyzer.getString(src.ruleLink, item, vars, src.jsLib, bindings)?.trim() ?: ""
        val pubDate = Analyzer.getString(src.rulePubDate, item, vars, src.jsLib, bindings)?.trim() ?: ""
        val html = renderArticle(src, item, vars, bindings)
        out.add(RssRepository.Article(title, link, pubDate, html, pageBase))
    }
    return RssRepository.RssPage(out, nextPageUrlOf(src, body, baseUri, vars, bindings), baseUri)
}

/** 在列表项上下文渲染正文（ruleDescription 模板 + style 注入） */
internal fun renderArticle(
    src: RssSource,
    item: Ctx,
    vars: Map<String, Any?>,
    bindings: Map<String, Any?>
): String {
    val desc = src.ruleDescription?.let {
        Analyzer.getString(it, item, vars, src.jsLib, bindings)
    } ?: ""
    // v0.4.65：外部内容净化——ruleDescription 结果直接拼进 WebView（JS 开启）的 HTML，
    // 站点侧注入的 <script>/onerror/javascript: 会拿到 WebView 里的 JS 桥能力。
    // v0.4.65（T-26）：articleStyle 语义接通——0=纯文本，1/空=按 HTML 渲染。
    // 旧版忽略该字段，纯文本源里的 Markdown 标记/尖括号会被当标签吞掉。
    val safeDesc = if (src.articleStyle == 0) {
        desc.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\n", "<br>")
    } else {
        sanitizeArticleHtml(desc)
    }
    val css = src.style ?: ""
    val styleBlock = if (css.isBlank()) "body{padding:12px;font-size:15px;line-height:1.7;word-break:break-all;}"
    else "body{padding:12px;font-size:15px;line-height:1.7;word-break:break-all;}\n$css"
    return buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<style>").append(styleBlock).append("</style></head><body>")
        append(safeDesc.ifBlank { "<p>（正文规则未提取到内容）</p>" })
        append("</body></html>")
    }
}
