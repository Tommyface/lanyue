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

/**
 * JS 可见类控制（黑名单制，v0.4.8）。
 * 前缀白名单注定枚举不完 Android 系统实现：真机上 HttpURLConnection 的实现类是
 * com.android.okhttp.*（不是 okhttp3.*），TLS 握手在 conscrypt，socket 读写走
 * libcore.io.Posix——都不是 java./javax. 前缀，白名单一漏网络就全挂。
 * 书源 JS 由用户自行导入（README 已声明风险自担），因此只拒绝明确的进程级危险类：
 */
/**
 * v0.4.65：Rhino 沙箱从"黑名单"改为"白名单 + 黑名单兜底"。
 * 旧实现只拦 Runtime/ProcessBuilder 等 7 个类，等于 `new java.io.File("/data/data/...")`、
 * `java.nio.file.Files`、`java.lang.System.getProperty`、`java.net.URL(...).openStream()`
 * 全都可用——一条书源规则即可读写应用私有目录、探测内网。
 */
private object LanShutter : ClassShutter {
    /** 明确禁止（即便落在下面的白名单前缀里也要拦） */
    private val denyExact = setOf(
        "java.lang.Runtime", "java.lang.ProcessBuilder", "java.lang.Process",
        "java.lang.Shutdown", "java.lang.ApplicationShutdownHooks",
        "java.lang.ClassLoader", "java.lang.SecurityManager", "java.lang.System",
        "java.lang.Thread", "java.lang.ThreadGroup", "java.lang.Class",
        "java.lang.Compiler", "java.lang.RuntimePermission",
        "java.lang.reflect.AccessibleObject", "java.lang.reflect.Method",
        "java.lang.reflect.Field", "java.lang.reflect.Constructor",
        "java.lang.invoke.MethodHandle", "java.lang.invoke.MethodHandles",
        "java.net.URL", "java.net.URI", "java.net.HttpURLConnection",
        "java.net.Socket", "java.net.InetAddress", "javax.script.ScriptEngineManager"
    )
    /** 拒绝的包/类前缀 */
    private val denyPrefix = listOf(
        "java.io.", "java.nio.", "java.net.", "java.lang.reflect.",
        "java.lang.invoke.", "java.security.", "java.util.concurrent.",
        "dalvik.", "dalvik.system.", "sun.", "com.android.internal.",
        "android.", "androidx.", "kotlin.", "kotlinx.",
        "io.lanread.app."
    )
    /** 允许的包前缀（只有这些能用） */
    private val allowPrefix = listOf(
        "java.lang.", "java.util.", "java.text.", "java.math.", "java.time.",
        "java.util.regex.", "org.jsoup.", "org.mozilla.javascript.",
        "org.mozilla.javascript.xml."
    )
    override fun visibleToScripts(fullClassName: String): Boolean {
        if (fullClassName in denyExact) return false
        if (denyPrefix.any { fullClassName.startsWith(it) }) return false
        return allowPrefix.any { fullClassName.startsWith(it) }
    }
}


/**
 * 执行 JS：jsLib 前置拼接后直接执行，脚本完成值（最后表达式语句的值）即结果。
 * 环境注入：result（上下文文本）、vars（含 baseUrl/key/page）、
 * java / cache / source 绑定（全局可见，this 解构亦可取得）。
 */
internal fun evalJs(
    code: String,
    ctx: Ctx,
    vars: Map<String, Any?>,
    jsLib: String?,
    bindings: Map<String, Any?>
): String? {
    val raw = evalJsRaw(code, ctx, vars, jsLib, bindings)
    return raw?.let {
        when (it) {
            is String -> it
            else -> Context.toString(it)
        }
    }
}

/**
 * evalJs 的原始对象版（v0.4.15）：@js: 列表规则可能返回
 * NativeArray / java.util.ArrayList（OmoFun parseList→arr()），
 * toString 会变乱码——getItems 需拿原始 List 拆 Ctx。
 */
/**
 * v0.4.65：线程级 Rhino 运行时复用。
 * 旧实现每次规则求值都 `Context.enter()` + `initStandardObjects()` + 重新执行整段 jsLib，
 * 一次搜索 5 个源 × 每源几十条规则 = 数百次标准库构建，是搜索卡顿的主要来源之一。
 * 现在按线程保留 Context 与 scope，jsLib 只在变化时重新装载。
 */
private class JsThreadRuntime {
    var cx: org.mozilla.javascript.Context? = null
    var scope: org.mozilla.javascript.Scriptable? = null
    var jsLibApplied: String? = null
}

private val jsRuntimeHolder = ThreadLocal<JsThreadRuntime>()

internal fun evalJsRaw(
    code: String,
    ctx: Ctx,
    vars: Map<String, Any?>,
    jsLib: String?,
    bindings: Map<String, Any?>
): Any? {
    val rt = jsRuntimeHolder.get() ?: JsThreadRuntime().also { jsRuntimeHolder.set(it) }
    val cx: org.mozilla.javascript.Context = rt.cx ?: run {
        val created = try {
            org.mozilla.javascript.Context.enter()
        } catch (e: Exception) {
            Analyzer.lastJsError = "Rhino Context.enter 失败：${e.message}"
            return null
        }
        // Android 上禁 JIT 字节码生成，纯解释模式（兼容性最好）
        created.optimizationLevel = -1
        // ES6 语法（const/箭头函数/解构赋值）：yck 等源的 jsLib 用 const{java,cache}=this 解构
        created.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6)
        created.setClassShutter(LanShutter)
        rt.cx = created
        created
    }
    Analyzer.lastJsError = null
    val prevRuleEval = currentRuleEval.get()
    try {
        val cachedScope = rt.scope
        val scope: org.mozilla.javascript.Scriptable =
            if (cachedScope != null && rt.jsLibApplied == jsLib) {
                cachedScope
            } else {
                // jsLib 变了（或首次）：重建标准对象并重新装载 jsLib
                val fresh = cx.initStandardObjects()
                // 供 jsLib 使用 Packages.org.jsoup 的简写
                cx.evaluateString(fresh, "var org = Packages.org;", "<polyfill>", 1, null)
                if (!jsLib.isNullOrBlank()) {
                    cx.evaluateString(fresh, jsLib, "<jsLib>", 1, null)
                }
                rt.scope = fresh
                rt.jsLibApplied = jsLib
                fresh
            }
        // result 注入原始上下文对象——列表项字段规则需要 Element 的 select/attr API
        val resultObj: Any? = when (val v = ctx.value) {
            is Element -> v
            is Document -> v
            null -> ""
            else -> v
        }
        scope.put("result", scope, resultObj ?: "")
        // v0.4.36：src 别名——部分书源 <js> chapterList 用 Jsoup.parse(src) 而非 result
        scope.put("src", scope, resultObj ?: "")
        for ((k, v) in vars) {
            scope.put(k, scope, v ?: "")
        }
        // java / cache / source：全局绑定（顶层 this 即 global，解构 this 也能取得）
        for ((k, v) in bindings) {
            scope.put(k, scope, v ?: "")
        }
        // v0.4.22：暴露当前规则上下文给 java.getString/getElements（933 ruleContent 等）
        currentRuleEval.set(RuleEvalContext(ctx, vars, jsLib, bindings))
        val ret = cx.evaluateString(scope, code, "<lanread>", 1, null)
        // NativeArray 等 Scriptable 包装为 Java 可用的 List（unwrap）
        return when (ret) {
            null -> {
                // 脚本完成值为 JS null（无异常抛出）——单独记录，与真异常区分（诊断用）
                Analyzer.lastJsError = "完成值为 null（无异常抛出）"
                null
            }
            else -> org.mozilla.javascript.Context.jsToJava(ret, Any::class.java)
        }
    } catch (e: Exception) {
        Analyzer.lastJsError = "${e.javaClass.simpleName}: ${e.message?.take(120)}"
        return null
    } catch (t: Throwable) {
        // StackOverflowError 等 java.lang.Error：Exception 捕不住，此前会静默返回 null
        Analyzer.lastJsError = "${t.javaClass.simpleName}: ${t.message?.take(120)}"
        return null
    } finally {
        currentRuleEval.set(prevRuleEval)
    }
}
