package io.lanread.app.source

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.Option
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Legado 规则求值引擎（兼容子集）—— 书源 + 订阅源 + 漫画源共用。
 *
 * 支持：
 *  - @css: 前缀 CSS 选择器（含 @attr 后缀）
 *  - $. / @json: / [ 开头的 JSONPath；JSON 对象上下文的无前缀字段名取值
 *  - @js: 与 {{...}} 模板（内容自动分流：规则表达式 / JS 脚本）
 *  - <js>...</js> 两段式规则：先执行 JS，返回值（JSON 字符串）作为新上下文，
 *    再求值剩余部分（如 "$.list"）
 *  - class.xxx / tag.xxx / id.xxx + 数字索引（含负索引 span.-1）+ @attr
 *  - 无前缀 token 的标签名识别（a/p/span/h2 直接按标签）
 *  - 规则末尾 ##regex[##replace] 净化；&& 并列 / || 兜底
 *  - jsLib 全局库注入 + java/cache/source 绑定（toast/put/get 变量存储）
 *  - baseUrl 变量注入（init/content 等规则的 JS 可读取当前页 URL）
 *  - ClassShutter 沙箱（jsoup / java 基础类 / crypto / net / io）
 * 暂不支持：XPath（// 开头）、对象型复合规则、POST 搜索
 */

internal val jsonConf = Configuration.builder()
    .options(Option.SUPPRESS_EXCEPTIONS)
    .build()


// ---------------- 选择器 / JSONPath ----------------

internal fun selectItems(body: String, baseUri: String, css: String): List<Ctx> {
    val els = Jsoup.parse(body, baseUri).select(css)
    val out = ArrayList<Ctx>(els.size)
    for (e in els) out.add(Ctx(e))
    return out
}

/** v0.4.43：JS 结果是否为空（null/空串/空列表） */
internal fun isJsResultEmpty(raw: Any?): Boolean = when (raw) {
    null -> true
    is List<*> -> raw.isEmpty()
    is String -> raw.isBlank()
    else -> Context.toString(raw).isBlank()
}

/** v0.4.38：XPath 预处理——Legado 的 //tag[-1] 负索引移除（通配全部匹配） */
internal fun normalizeXPath(xpath: String): String =
    xpath.replace(Regex("""//(\w+)\[-1\]"""), "//$1")

/** v0.4.38：XPath 列表规则（// 开头）——jsoup selectXpath */
internal fun selectByXPath(body: String, baseUri: String, xpath: String): List<Ctx> {
    return try {
        val doc = Jsoup.parse(body, baseUri)
        val els = doc.selectXpath(normalizeXPath(xpath))
        val out = ArrayList<Ctx>(els.size)
        for (e in els) out.add(Ctx(e))
        out
    } catch (e: Exception) {
        emptyList()
    }
}

/** v0.4.38：XPath 字符串规则（// 开头）——取第一个匹配元素的属性/文本 */
internal fun evalXPathSingle(ctx: Ctx, xpath: String): String? {
    return try {
        val root = ctx.asElement() ?: return null
        val els = root.selectXpath(normalizeXPath(xpath))
        if (els.isEmpty()) null
        else {
            val el = els.first() ?: return null
            // 末尾 @attr 取属性，否则取文本
            val attr = xpath.substringAfterLast("@").trim()
            when {
                attr.isNotBlank() && attr != "text" && attr != "html" -> {
                    val abs = el.absUrl(attr)
                    if (abs.isNotBlank()) abs else el.attr(attr)
                }
                attr == "html" -> el.html()
                else -> el.text()
            }
        }
    } catch (e: Exception) {
        null
    }
}

// ---------------- 字符串字段规则 ----------------


internal class Raw(val value: Any?) {
    fun stringified(): String? = when (value) {
        null -> null
        is String -> value
        is List<*> -> value.joinToString(" ") { it?.toString() ?: "" }
        is Map<*, *> -> value.values.joinToString(" ") { it?.toString() ?: "" }
        else -> value.toString()
    }
}

internal fun readJson(ctx: Ctx, path: String): Raw? {
    val parsed: DocumentContext = try {
        when (val v = ctx.value) {
            is String -> JsonPath.using(jsonConf).parse(v)
            else -> JsonPath.using(jsonConf).parse(v as Any)
        }
    } catch (e: Exception) {
        return null
    }
    return try {
        Raw(parsed.read(path))
    } catch (e: Exception) {
        null
    }
}

// ---------------- legado 默认选择器语法 ----------------

internal val HTML_TAGS = setOf(
    "a", "p", "span", "div", "li", "ul", "ol", "table", "tr", "td", "th",
    "h1", "h2", "h3", "h4", "h5", "h6", "img", "em", "strong", "b", "i",
    "article", "section", "header", "footer", "small", "pre", "code",
    "button", "input", "label", "form", "nav", "main", "dl", "dt", "dd"
)

internal fun isIndexToken(t: String): Boolean = t.matches(Regex("-?\\d+"))

/** v0.4.23：常见 HTML 属性名（纯属性规则的自身取值判定） */
internal val ATTR_NAMES = setOf(
    "title", "href", "src", "alt", "class", "id", "name", "value",
    "content", "property", "rel", "type", "style", "width", "height",
    "data-original", "data-src", "data-url", "data-title", "data-rid",
    "charset", "lang", "target", "placeholder"
)

/** v0.4.23：裸文本规则（text/ownText/html/all）——列表项自身内容（茂林 chapterName=text） */
internal val SELF_TEXT_RULES = setOf("text", "textNodes", "ownText", "html", "allHtml", "all")

/** "class.bookbox.0"→(".bookbox",0)；"span.-1"→("span",-1)；"h2"→("h2",null)
 *
 * v0.4.23：①含空格/冒号/属性选择器的规则是原生 CSS（dt a@text / meta[property="…"]@content）
 * 原样返回交 jsoup——旧版把 "dt a" 当 class 拼成 .dt a 必然空；
 * ②tag 模式后续 token 非标签名时是 class（dl.kb-b → "dl.kb-b"）——旧版直接拼接成 dlkb-b。 */
internal fun splitSelector(rule: String): Pair<String, Int?> {
    val r = rule.substringBefore("@").trim()
    if (r.contains(' ') || r.contains(':') || r.contains('[')) {
        return r to null
    }
    // v0.4.27：# 开头是 id 选择器（`#ccontent@html`）——旧版按 class 拼成 .#ccontent 废串
    if (r.startsWith("#")) {
        return r to null
    }
    val tokens = r.split('.').filter { it.isNotBlank() }
    val css = StringBuilder()
    var index: Int? = null
    var mode: String? = null
    var first = true
    for (t in tokens) {
        if (isIndexToken(t)) {
            index = t.toInt()
            continue
        }
        if (first) {
            first = false
            when {
                t == "class" || t == "text" || t == "children" || t == "childs" -> mode = "class"
                t == "id" -> mode = "id"
                t == "tag" -> mode = "tag"
                t in HTML_TAGS -> mode = "tag"   // 无前缀的常见标签名
                else -> mode = "class"           // 其余按类名
            }
            when (mode) {
                "class" -> css.append(".").append(t)
                "tag" -> css.append(t)
                else -> Unit
            }
        } else {
            when (mode) {
                "id" -> css.append("#").append(t)
                "tag" -> {
                    // 后续 token：标签名 → 子元素；否则 class（dl.kb-b → dl.kb-b）
                    if (t in HTML_TAGS) css.append(" ").append(t) else css.append(".").append(t)
                }
                else -> css.append(".").append(t)
            }
        }
    }
    return css.toString() to index
}

internal fun attrOf(rule: String): String? {
    val at = rule.lastIndexOf('@')
    return if (at > 0 && !rule.startsWith("@") && at < rule.length - 1) {
        rule.substring(at + 1).trim()
    } else null
}

internal fun selectByCss(root: Element, css: String, index: Int?, attr: String?): String? {
    if (css.isBlank()) return null
    val els = root.select(css)
    if (els.isEmpty()) return null
    val el = when {
        index == null -> els.first()
        index >= 0 -> els.getOrNull(index)
        else -> els.getOrNull(els.size + index)   // 负索引：倒数
    } ?: return null
    return when (attr) {
        null, "text", "textNodes", "ownText" -> el.text()
        "html", "allHtml" -> el.html()
        "all" -> el.outerHtml()
        else -> {
            val abs = el.absUrl(attr)
            if (abs.isNotBlank()) abs else el.attr(attr)
        }
    }
}

/** v0.4.37：多步选择器链（class.nrbt@tag.a.0@href）——逐 @ 段选元素，最后段取属性/文本 */
internal fun evalMultiStepSelector(root: Element, rule: String): String? {
    val steps = rule.split("@").map { it.trim() }.filter { it.isNotBlank() }
    if (steps.isEmpty()) return null
    var current: Element = root
    // 中间步骤：选择子元素
    for (i in 0 until steps.size - 1) {
        val (css, index) = splitSelector(steps[i])
        if (css.isBlank()) return null
        val els = current.select(css)
        if (els.isEmpty()) return null
        current = when {
            index == null -> els.first() ?: return null
            index >= 0 -> els.getOrNull(index) ?: return null
            else -> els.getOrNull(els.size + index) ?: return null
        }
    }
    // 最后一步：取属性或文本
    val last = steps.last()
    return when (last) {
        "text", "textNodes", "ownText" -> current.text()
        "html", "allHtml" -> current.html()
        "all" -> current.outerHtml()
        in ATTR_NAMES -> {
            val abs = current.absUrl(last)
            if (abs.isNotBlank()) abs else current.attr(last)
        }
        else -> {
            // 最后一步也可能是选择器+索引（如 tag.a.0 无属性时取文本）
            val (css, index) = splitSelector(last)
            if (css.isNotBlank()) {
                val els = current.select(css)
                if (els.isEmpty()) null
                else {
                    val el = when {
                        index == null -> els.first() ?: return null
                        index >= 0 -> els.getOrNull(index)
                        else -> els.getOrNull(els.size + index)
                    } ?: return null
                    el.text()
                }
            } else current.text()
        }
    }
}

/** 末尾 ##regex[##replace] 净化 */
internal fun applyFilter(raw: String, filter: String): String {
    if (filter.isBlank()) return raw
    val parts = filter.split("##")
    if (parts.isEmpty() || parts[0].isBlank()) return raw
    val repl = parts.getOrNull(1) ?: ""
    return try {
        raw.replace(Regex(parts[0]), repl)
    } catch (e: Exception) {
        raw
    }
}

// ---------------- Rhino JS ----------------

