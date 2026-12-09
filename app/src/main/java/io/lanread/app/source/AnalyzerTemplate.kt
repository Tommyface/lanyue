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

// ---------------- 模板替换 ----------------

/** v0.4.22：整段 JS 返回值里的 {{page}} 等占位符继续由模板系统替换
 *（8100 型 OmoFun searchUrl：JS 返回 '...----------{{page}}---.html'）。
 * 与旧版 v0.4.15 的二次替换语义对齐，但作用于整段 JS 分支。 */
internal fun secondPass(
    ret: String,
    ctx: Ctx,
    vars: Map<String, Any?>,
    jsLib: String?,
    bindings: Map<String, Any?>
): String {
    if (!ret.contains("{{")) return ret
    return try {
        val second = Analyzer.evalTemplate(ret, ctx, vars, jsLib, bindings)
        if (second == ret) ret else second
    } catch (e: Exception) {
        ret
    }
}

/** {{key}} 模板替换用：URL 百分号编码（空格→%20） */
internal fun urlEncode(s: String): String =
    java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/**
 * v0.4.23：JS 代码内嵌 {{规则}} 占位替换（七猫 `@js:qmDetail('{{$.id}}')`）。
 * {{$.id}} → getString 对当前 item 上下文求值；{{js 表达式}} → evalJs；
 * 不命中变量/求值失败的占位原样保留（脚本侧自行兜底）。
 */
internal fun fillPlaceholders(
    code: String,
    ctx: Ctx,
    vars: Map<String, Any?>,
    jsLib: String?,
    bindings: Map<String, Any?>
): String {
    if (!code.contains("{{")) return code
    val sb = StringBuilder()
    var i = 0
    while (i < code.length) {
        val s = code.indexOf("{{", i)
        if (s < 0) {
            sb.append(code.substring(i)); break
        }
        sb.append(code.substring(i, s))
        val e = code.indexOf("}}", s + 2)
        if (e < 0) {
            sb.append(code.substring(s)); break
        }
        val ph = code.substring(s + 2, e)
        val v: String? = when {
            ph.startsWith("@") || ph.startsWith("$.") || ph.startsWith(".") || ph.startsWith("[") ->
                Analyzer.getString(ph, ctx, vars, jsLib, bindings)
            else -> try {
                evalJs(ph, ctx, vars, jsLib, bindings)
            } catch (ex: Exception) {
                null
            }
        }
        sb.append(v ?: code.substring(s, e + 2))
        i = e + 2
    }
    return sb.toString()
}

// ---------------- JSONPath ----------------

