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

/** java.getString/getElements 的当前规则上下文（线程本地：JS 在调用线程同步执行） */
internal class RuleEvalContext(
    val ctx: Ctx,
    val vars: Map<String, Any?>,
    val jsLib: String?,
    val bindings: Map<String, Any?>
)

internal val currentRuleEval = ThreadLocal<RuleEvalContext?>()

object Analyzer {

    /**
     * 最近一次 JS 执行异常（诊断透出用；每次 evalJs 开场清零）。
     * v0.4.65：改为线程本地——聚合搜索/并发预取时多个源在同一时刻执行 JS，
     * 旧的全局 @Volatile 会被后一个源覆盖，用户看到的错误信息常来自别的源。
     */
    private val lastJsErrorHolder = ThreadLocal<String?>()
    var lastJsError: String?
        get() = lastJsErrorHolder.get()
        set(v) { lastJsErrorHolder.set(v) }


    fun getItems(
        body: String,
        baseUri: String,
        rule: String?,
        vars: Map<String, Any?> = emptyMap(),
        jsLib: String? = null,
        bindings: Map<String, Any?> = emptyMap()
    ): List<Ctx> {
        if (rule.isNullOrBlank()) return emptyList()
        val r = rule.trim()
        // v0.4.38：|| 多规则 fallback（像 getString 一样分割）
        if (r.contains("||")) {
            for (p in r.split("||")) {
                val result = getItems(body, baseUri, p.trim(), vars, jsLib, bindings)
                if (result.isNotEmpty()) return result
            }
            return emptyList()
        }
        return try {
            when {
                r.startsWith("@js:") -> {
                    // 整段 JS 列表规则（v0.4.15）：OmoFun 等源 bookList 为 @js:(function(){...})()
                    // 返回值可能是 List（JS Array 或 java.util.ArrayList）/ JSON 数组字符串 / 单对象
                    val raw = evalJsRaw(r.removePrefix("@js:"), Ctx(body), vars, jsLib, bindings)
                    when (raw) {
                        is List<*> -> raw.map { Ctx(it) }
                        else -> {
                            val s = raw?.let { Context.toString(it) } ?: return emptyList()
                            if (s.isBlank()) emptyList()
                            else {
                                val v = readJson(Ctx(s), "$")?.value
                                when (v) {
                                    is List<*> -> v.map { Ctx(it) }
                                    else -> listOf(Ctx(s))
                                }
                            }
                        }
                    }
                }
                r.startsWith("<js>") -> {
                    // 两段式：<js>脚本</js> 后半段（如 $.list / dl.kb-c / div.kb-c）
                    val end = r.indexOf("</js>")
                    if (end < 0) return emptyList()
                    val js = r.substring(4, end)
                    val rest = r.substring(end + 5).trim()
                    // v0.4.36：用 evalJsRaw 拿原始对象（List/String），避免 evalJs 把 NativeArray 转字符串
                    val jsRaw = evalJsRaw(js, Ctx(body), vars, jsLib, bindings)
                    // v0.4.43：JS 失败或返回空时回退后半段规则（Legado 语义——
                    // <js>or7Toc(...)</js>div.kb-c = JS 优先，失败回退 CSS div.kb-c；
                    // 旧版 JS 失败直接返回空，回退段永远不执行 → 目录空）
                    if (jsRaw == null || isJsResultEmpty(jsRaw)) {
                        if (rest.isBlank()) return emptyList()
                        return getItems(body, baseUri, rest, vars, jsLib, bindings)
                    }
                    // 统一转成 List<Ctx>
                    val itemsList: List<*> = when (jsRaw) {
                        is List<*> -> jsRaw
                        is String -> {
                            if (jsRaw.isBlank()) emptyList()
                            else readJson(Ctx(jsRaw), "$")?.value as? List<*> ?: emptyList()
                        }
                        else -> {
                            val s = Context.toString(jsRaw)
                            if (s.isBlank()) emptyList()
                            else readJson(Ctx(s), "$")?.value as? List<*> ?: emptyList()
                        }
                    }
                    if (itemsList.isEmpty()) {
                        // v0.4.43：JS 返回空列表时也回退后半段
                        if (rest.isBlank()) return emptyList()
                        val cssResult = getItems(body, baseUri, rest, vars, jsLib, bindings)
                        if (cssResult.isNotEmpty()) return cssResult
                        // v0.4.49：JS + CSS 都失败时，尝试常见章节列表 CSS（or7Toc 因 or7BookId
                        // 正则不匹配 /or7b/ 而失败，但页面本身有 MLlist）
                        val commonSels = arrayOf("ul.MLlist li a", ".MLlist li a", "ul li a", "div.kb-c a")
                        for (sel in commonSels) {
                            val r = getItems(body, baseUri, sel, vars, jsLib, bindings)
                            if (r.isNotEmpty()) return r
                        }
                        return emptyList()
                    }
                    if (rest.isBlank()) {
                        itemsList.map { Ctx(it) }
                    } else if (rest.startsWith("$")) {
                        // 后半段 JSONPath：从 JS 返回的 JSON 串中提取
                        val s = if (jsRaw is String) jsRaw else Context.toString(jsRaw)
                        val v = readJson(Ctx(s), rest)?.value
                        if (v is List<*>) v.map { Ctx(it) } else emptyList()
                    } else {
                        // Legado 默认语法（dl.kb-b / a.xxx）：jsResult 作新 body 递归求值
                        val s = if (jsRaw is String) jsRaw else Context.toString(jsRaw)
                        getItems(s, baseUri, rest, vars, jsLib, bindings)
                    }
                }
                r.startsWith("@css:") -> {
                    // v0.4.25：<js> 后缀剥离——Legado 语义「@css:SEL<js>code</js>」=
                    // CSS 选中元素集合 → JS 以 result=集合 过滤/转换（8140 爱看吧 chapterList：
                    // 去重/过滤章节项）。旧版 sel 含 <js> 废串 → jsoup 0 命中 → 目录空 → 正文报错。
                    var bodyRule = r.removePrefix("@css:")
                    var jsSuffix: String? = null
                    val jsIdx = bodyRule.indexOf("<js>")
                    if (jsIdx > 0) {
                        val jsEnd = bodyRule.indexOf("</js>", jsIdx)
                        if (jsEnd > 0) {
                            jsSuffix = bodyRule.substring(jsIdx + 4, jsEnd).trim()
                            bodyRule = bodyRule.substring(0, jsIdx).trim()
                        }
                    }
                    val sel = bodyRule.substringBefore("@").trim()
                    if (jsSuffix == null) {
                        selectItems(body, baseUri, sel)
                    } else {
                        val els = selectItems(body, baseUri, sel)
                        if (els.isEmpty()) return emptyList()
                        return try {
                            val raw = evalJsRaw(jsSuffix, Ctx(els.map { it.value }.toList()), vars, jsLib, bindings)
                            when (raw) {
                                is List<*> -> raw.map { Ctx(it) }
                                else -> {
                                    val s = raw?.let { Context.toString(it) } ?: return emptyList()
                                    if (s.isBlank()) emptyList()
                                    else {
                                        val v = readJson(Ctx(s), "$")?.value
                                        when (v) {
                                            is List<*> -> v.map { Ctx(it) }
                                            else -> listOf(Ctx(s))
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                }
                r.startsWith("$.") || r.startsWith("@json:") || r.startsWith("[") -> {
                    val path = if (r.startsWith("@json:")) r.removePrefix("@json:") else r
                    val res = readJson(Ctx(body), path)
                    val v = res?.value
                    if (v is List<*>) v.map { Ctx(it) } else emptyList()
                }
                r.startsWith("//") -> selectByXPath(body, baseUri, r)
                else -> {
                    // v0.4.23：①含空格 / # 开头的规则是原生 CSS（群小说 #hotcontent .item），
                    // 整串交 jsoup——旧版 splitSelector 会把 # 开头 token 当 class 拼成 .#xxx 废选择器；
                    // ②body 是 JSON（七猫 API）时无前缀规则（data.books）按 JSONPath 处理。
                    val trimmedBody = body.trimStart()
                    val bodyIsJson = trimmedBody.startsWith("{") || trimmedBody.startsWith("[")
                    val looksNativeCss = r.contains(' ') || r.startsWith("#") || r.contains(">") || r.contains("~")
                    when {
                        bodyIsJson && !looksNativeCss -> {
                            val path = if (r.startsWith("$")) r else "$." + r
                            val v = readJson(Ctx(body), path)?.value
                            if (v is List<*>) v.map { Ctx(it) } else emptyList()
                        }
                        looksNativeCss -> selectItems(body, baseUri, r.substringBefore("@").trim())
                        else -> {
                            // 中缀 @=子选择（Legado 语义 ".layui-card-body@.ylist"= 卡片下的 .ylist 条目）：
                            // 第二段以 . 开头或为常见标签 → 层级 CSS；末尾 @href 等 attr 词仍走属性提取。
                            // 旧版丢掉 @ 后段，列表项错位为整卡 → 条目内规则（a@href 等）提取落空。
                            val at = r.indexOf('@')
                            val descendant = at > 0 && r.substring(at + 1).let { seg ->
                                (seg.startsWith(".") || seg.startsWith("#") || HTML_TAGS.contains(seg.substringBefore('.').trim()))
                            }
                            val sel = if (descendant) {
                                r.split('@').filter { it.isNotBlank() }
                                    .joinToString(" ") { splitSelector(it).component1() }
                            } else r.substringBefore("@").trim()
                            selectItems(body, baseUri, splitSelector(sel).component1())
                        }
                    }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }


    fun getString(
        rule: String?,
        ctx: Ctx,
        vars: Map<String, Any?> = emptyMap(),
        jsLib: String? = null,
        bindings: Map<String, Any?> = emptyMap()
    ): String? {
        if (rule.isNullOrBlank()) return null
        val r = rule.trim()
        // 整段 JS 规则（v0.4.16）：跳过 ||/&&/## 切分与 {{ 模板分流。
        // JS 代码里遍地是 ||（String(result||'')、j.data||j.list）——一切分脚本就碎成残段，
        // Rhino 解析报 EvaluatorException: missing ) after argument list（真机实测根因）。
        // 漫蛙 <js>…</js> 与 OmoFun @js:(function(){…})() 的 init 均为此形态。
        if (r.startsWith("<js>") || r.startsWith("@js:")) {
            return try {
                // v0.4.23：整段 JS 内嵌的 {{$.id}} 等 {{规则}} 占位先替换再执行
                //（七猫 bookUrl=`@js:qmDetail('{{$.id}}')`——JS 字符串里的模板）。
                // 仅处理 {{}} 出现在 JS 字符串内的场景：逐段求值拼回。
                val prepared = if (r.contains("{{") && r.contains("}}")) {
                    fillPlaceholders(r, ctx, vars, jsLib, bindings)
                } else r
                evalMain(prepared, ctx, vars, jsLib, bindings)
            } catch (e: Exception) {
                null
            }
        }
        if (r.contains("{{") && r.contains("}}")) {
            val tpl = evalTemplate(r, ctx, vars, jsLib, bindings)
            if (tpl.isNotBlank()) return tpl
        }
        // v0.4.23：@js: 中缀两段式（爱奇艺漫画 bookUrl=`$.bookId@js:kbDetailUrl(result)`）：
        // 前段提取值作为 result 传入后段 JS——Legado 的字段级 JS 管道。
        // 后段返回值里保留的 {{kbSignTail(...)}} 占位继续模板替换（kbDetailUrl 拼签名 URL 场景）。
        if (!r.startsWith("@js:")) {
            val ji = r.indexOf("@js:")
            if (ji > 0) {
                val front = r.substring(0, ji).trim()
                val jsCode = r.substring(ji + 4)
                if (front.isNotBlank() && jsCode.isNotBlank()) {
                    val frontVal = getString(front, ctx, vars, jsLib, bindings) ?: return null
                    return try {
                        val jsRet = evalJs(jsCode, Ctx(frontVal), vars, jsLib, bindings) ?: return null
                        if (jsRet.contains("{{")) secondPass(jsRet, ctx, vars, jsLib, bindings) else jsRet
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }
        if (r.contains("||")) {
            for (p in r.split("||")) {
                getString(p, ctx, vars, jsLib, bindings)?.let { return it }
            }
            return null
        }
        if (r.contains("&&")) {
            return r.split("&&")
                .mapNotNull { getString(it, ctx, vars, jsLib, bindings) }
                .joinToString("\n")
        }
        var main = r
        var filter: String? = null
        val hi = r.indexOf("##")
        if (hi >= 0) {
            main = r.substring(0, hi)
            filter = r.substring(hi + 2)
        }
        return try {
            val value = evalMain(main, ctx, vars, jsLib, bindings)
            if (value != null && filter != null) applyFilter(value, filter) else value
        } catch (e: Exception) {
            null
        }
    }


    private fun evalMain(
        r: String,
        ctx: Ctx,
        vars: Map<String, Any?>,
        jsLib: String?,
        bindings: Map<String, Any?>
    ): String? {
        if (r.isBlank()) return null
        return when {
            r.startsWith("<js>") -> {
                // 两段式：JS 结果作为新上下文，再求值剩余规则
                val end = r.indexOf("</js>")
                if (end < 0) return null
                val js = r.substring(4, end)
                val rest = r.substring(end + 5).trim()
                val jsResult = evalJs(js, ctx, vars, jsLib, bindings)
                if (jsResult == null) null
                else if (rest.isBlank()) jsResult
                else getString(rest, Ctx(jsResult), vars, jsLib, bindings)
            }
            r.startsWith("@js:") -> evalJs(r.removePrefix("@js:"), ctx, vars, jsLib, bindings)
            r.startsWith("$.") || r.startsWith("@json:") -> {
                val path = if (r.startsWith("@json:")) r.removePrefix("@json:") else r
                readJson(ctx, path)?.stringified()
            }
            r.startsWith("//") -> evalXPathSingle(ctx, r)
            r.startsWith("@css:") -> {
                // v0.4.22：@css: 后是完整 CSS 选择器（nth-of-type/>/伪类等高级语法），
                // 不能走 splitSelector 的 Legado token 切分（点号会把伪类/组合器拆烂）。
                // v0.4.25：<js> 后缀剥离（字段规则 `@css:SEL<js>code</js>`——提取值作 result 传 JS）。
                var bodyRule = r.removePrefix("@css:")
                var jsSuffix: String? = null
                val jsIdx = bodyRule.indexOf("<js>")
                if (jsIdx > 0) {
                    val jsEnd = bodyRule.indexOf("</js>", jsIdx)
                    if (jsEnd > 0) {
                        jsSuffix = bodyRule.substring(jsIdx + 4, jsEnd).trim()
                        bodyRule = bodyRule.substring(0, jsIdx).trim()
                    }
                }
                val root = ctx.asElement() ?: return null
                val raw = selectByCss(root, bodyRule.substringBefore("@").trim(), null, attrOf(bodyRule))
                if (jsSuffix == null) raw
                else {
                    if (raw.isNullOrBlank()) null
                    else try {
                        evalJs(jsSuffix, Ctx(raw), vars, jsLib, bindings)
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            else -> {
                // 前导 @ 容错（v0.4.14）：Legado 规则 `@a@href` / `@span.-2@text`（yck 订阅源
                // ruleDescription/rulePubDate 的实用写法）此前 splitSelector 截到空前缀 → css 为空
                // → 提取 null → 一键导入 URL 残缺（/yuedu//json/id/.json）与时间行空白。
                // @js:/@css:/@json: 已在前面分支处理，此处剩余前导 @ 一律剥离。
                val rr = if (r.startsWith("@")) r.substring(1) else r
                val v = ctx.value
                // v0.4.23：纯属性名规则（`@title` / `@href`）与裸文本规则（`text`/`html`）——
                // 列表项已是目标元素时 Legado 语义是取自身属性/文本（搬山人 @title、茂林 text）。
                val selfEl = ctx.asElement()
                val selfText = rr in SELF_TEXT_RULES
                val selfAttr = rr in ATTR_NAMES
                when {
                    selfText && selfEl != null -> when (rr) {
                        "html", "allHtml" -> selfEl.html()
                        "all" -> selfEl.outerHtml()
                        "ownText" -> selfEl.ownText()
                        else -> selfEl.text()
                    }
                    selfAttr && selfEl != null -> {
                        val abs = selfEl.absUrl(rr)
                        if (abs.isNotBlank()) abs else selfEl.attr(rr)
                    }
                    else -> {
                // JSON 字符串上下文（如 ruleBookInfo.init 的 JS 返回值）：
                // 裸字段名按 $.key 取，否则 name/author/tocUrl 等全部提取失败（v0.4.10 修复）
                val jsonLike = v is String && v.trimStart().let { it.startsWith("{") || it.startsWith("[") }
                val root = if (jsonLike) null else ctx.asElement()
                if (root != null) {
                    // v0.4.37：多步选择器链（class.nrbt@tag.a.0@href）——
                    // 旧版 splitSelector 只处理第一步，attrOf 只取最后一步，中间 @tag.a.0 丢失
                    val atCount = rr.count { it == '@' }
                    if (atCount >= 2) {
                        evalMultiStepSelector(root, rr)
                    } else {
                        val (css, index) = splitSelector(rr)
                        selectByCss(root, css, index, attrOf(rr))
                    }
                } else if (v is Map<*, *> || v is List<*> || jsonLike) {
                    readJson(ctx, "$." + rr)?.stringified()
                } else null
                }
            }
            }
        }
    }

    // ---------------- {{...}} 模板 ----------------


    /** 对外脚本执行入口（登录页 action 等独立脚本场景）：loginUrl 作前置库 */
    fun runJs(
        code: String,
        vars: Map<String, Any?> = emptyMap(),
        jsLib: String? = null,
        bindings: Map<String, Any?> = emptyMap()
    ): String? = evalJs(code, Ctx(""), vars, jsLib, bindings)


    /** 旧签名（书源搜索 URL 等）：无 jsLib / bindings */
    fun evalTemplate(template: String, vars: Map<String, Any?>): String =
        evalTemplate(template, Ctx(""), vars, null, emptyMap())

    /**
     * 模板求值：{{...}} 内容自动分流——
     *   @xxx / $.xxx / .xxx / //xxx / [ 开头 → 规则表达式（getString）
     *   key/searchKey → URL 编码值（Legado 模板语义；JS 脚本内部的 key 变量则是原始值）
     *   其余 → JS 脚本（可带 jsLib 与绑定）
     */
    fun evalTemplate(
        template: String,
        ctx: Ctx,
        vars: Map<String, Any?>,
        jsLib: String?,
        bindings: Map<String, Any?>
    ): String {
        // 整段 JS URL（v0.4.17）：searchUrl 形如 <js>...host+'/legado/search?key='+encodeURIComponent(key)...</js>
        // （墨阅·起点等源）——无 {{}} 也需执行 JS；注意切分前短路（JS 内 || 会被模板字符扫描忽略，但保险起见先判前缀）
        val t = template.trim()
        if (t.startsWith("<js>")) {
            val end = t.indexOf("</js>")
            val code = if (end > 0) t.substring(4, end) else t.removePrefix("<js>")
            // v0.4.22：JS 失败不再回退原始模板（旧版会把 <js>... 当 URL 去 404，报错被掩盖）——
            // 返回空串，调用方用 lastJsError 拼可读原因
            val ret = evalJs(code.trim(), ctx, vars, jsLib, bindings) ?: return ""
            return secondPass(ret, ctx, vars, jsLib, bindings)
        }
        if (t.startsWith("@js:")) {
            val ret = evalJs(t.removePrefix("@js:"), ctx, vars, jsLib, bindings) ?: return ""
            return secondPass(ret, ctx, vars, jsLib, bindings)
        }
        if (!template.contains("{{")) return template
        val sb = StringBuilder()
        var i = 0
        while (i < template.length) {
            val s = template.indexOf("{{", i)
            if (s < 0) {
                sb.append(template.substring(i)); break
            }
            sb.append(template.substring(i, s))
            val e = template.indexOf("}}", s + 2)
            if (e < 0) {
                sb.append(template.substring(s)); break
            }
            val code = template.substring(s + 2, e)
            val v: String? = when {
                code.startsWith("@") || code.startsWith("$.") ||
                    code.startsWith(".") || code.startsWith("//") ||
                    code.startsWith("[") ->
                    getString(code, ctx, vars, jsLib, bindings)
                // {{key}}/{{searchKey}}：URL 模板语义——直接替换为百分号编码值
                code == "key" || code == "searchKey" ->
                    (vars[code] as? String)?.let { urlEncode(it) }
                else -> evalJs(code, ctx, vars, jsLib, bindings)
            }
            sb.append(v ?: "")
            i = e + 2
        }
        // 二次模板替换（v0.4.15）：@js: 整段脚本（OmoFun searchUrl IIFE）返回值里
        // 会保留 {{page}} 等占位符供模板系统继续替换——首轮结果仍含 {{ 时再跑
        // 一轮（只做一轮；变量不命中的占位符原样保留）
        val out = sb.toString()
        if (!out.contains("{{") || out == template) return out
        return try {
            val second = evalTemplate(out, ctx, vars, jsLib, bindings)
            // 仍含 {{ 且与首轮相同 → 说明是无法解析的占位符，保留原样
            if (second == out) out else second
        } catch (e: Exception) {
            out
        }
    }

    /** v0.4.22：整段 JS 返回值里的 {{page}} 等占位符继续由模板系统替换
     *（8100 型 OmoFun searchUrl：JS 返回 '...----------{{page}}---.html'）。
     * 与旧版 v0.4.15 的二次替换语义对齐，但作用于整段 JS 分支。 */
}
