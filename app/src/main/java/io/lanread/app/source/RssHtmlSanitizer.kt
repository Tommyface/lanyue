package io.lanread.app.source

/**
 * v0.4.65：订阅源正文净化——去脚本/内嵌框架/事件属性/javascript: 链接。
 * 只做"去危险能力"，不剥正常排版标签（这些源靠 HTML 排版，剥净会毁版式）。
 */
internal fun sanitizeArticleHtml(html: String): String {
    if (html.isBlank()) return html
    var s = html
    // 整段删除可执行/可嵌套容器（连同内容）
    s = s.replace(
        Regex("(?is)<\\s*(script|iframe|object|embed|frame|frameset|applet|base)\\b[^>]*>.*?<\\s*/\\s*\\1\\s*>"),
        ""
    )
    s = s.replace(Regex("(?is)<\\s*(script|iframe|object|embed|frame|frameset|applet|base)\\b[^>]*/?\\s*>"), "")
    // 去掉内联事件处理器：onclick= / onerror= / onload= ...
    s = s.replace(Regex("(?i)\\son[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)"), "")
    // 去掉 javascript: / vbscript: / data:text/html 协议链接
    s = s.replace(Regex("(?i)(href|src|action)\\s*=\\s*(\"|')?\\s*(javascript|vbscript|data\\s*:\\s*text/html)"), "$1=\"#")
    return s
}
