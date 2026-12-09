package io.lanread.app.source

import org.jsoup.Jsoup

/** 抓单页正文 + 提取下一页链接（nextContentUrl 规则，相对链接按当前页补全） */
internal fun fetchContentPage(
    src: BookSource,
    rule: String,
    nextRule: String?,
    currentUrl: String,
    srcHome: String,
    srcHeaders: Map<String, String>?,
    vars: Map<String, Any?>,
    bindings: Map<String, Any>
): Pair<String, String?> {
    val jsLib = src.jsLib
    val partHtml: String?
    var nextPage: String? = null
    // v0.4.26：<js>/@js: 正文规则 result=原始 HTML 字符串（Legado 语义——8145 群小说
    // qsContent(result) 用正则从 HTML 串提取；传 jsoup Document 会被 Rhino 拒绝
    // String() 转换）。非 JS 规则（@css:/class.xxx）仍走 Element 上下文。
    // v0.4.28：每页只抓一次——旧版 nextContentUrl 提取时二次请求整页，弱网/反爬源
    // 双倍流量易触发验证页导致翻页抓取中断；正文与翻页规则复用同一份 body。
    val body = runCatching { Http.get(currentUrl, srcHome, srcHeaders) }.getOrElse { "" }
    val isJsRule = rule.trim().startsWith("<js>") || rule.trim().startsWith("@js:")
    val isJsonBody = body.trimStart().startsWith("{") || body.trimStart().startsWith("[")
    val ctx = if (isJsRule || isJsonBody) Ctx(body) else Ctx(Jsoup.parse(body, currentUrl))
    // nextContentUrl 规则的 ctx 口径与旧版一致（JSON body 走字符串，否则 jsoup Document）
    val ctxNext = if (isJsonBody) Ctx(body) else Ctx(Jsoup.parse(body, currentUrl))
    partHtml = Analyzer.getString(rule, ctx, vars, jsLib, bindings)
    if (!nextRule.isNullOrBlank()) {
        // nextContentUrl 在当前页 body 上提取（文本/漫画通用），失败即无下一页
        nextPage = try {
            Analyzer.getString(nextRule, ctxNext, vars, jsLib, bindings)?.trim()
        } catch (e: Exception) {
            null
        }
    }
    return (partHtml ?: "") to nextPage
}
