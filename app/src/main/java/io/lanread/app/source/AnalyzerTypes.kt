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

// ---------------- 求值上下文与 JS 绑定对象（原 Analyzer 嵌套类，v0.4.67 提为顶层） ----------------

/** 求值上下文：jsoup Element / Document，或 JSON 反序列化后的 Map/List/字符串 */
class Ctx(val value: Any?) {
    fun asElement(): Element? = when (value) {
        is Element -> value
        is Document -> value.body()
        else -> null
    }
}


class JsCache {
    private val mem = ConcurrentHashMap<String, Any?>()
    fun getFromMemory(key: String?): Any? = key?.let { mem[it] }
    /** v0.4.65：null 值不再直接塞进 ConcurrentHashMap（会抛 NPE 并污染 lastJsError），
     *  Legado 语义里 cache.put(k, null) 等价于删除该键。 */
    fun putMemory(key: String?, value: Any?) {
        if (key == null) return
        if (value == null) mem.remove(key) else mem[key] = value
    }
}


class JsSource(
    private val variable: String,
    private val store: MutableMap<String, String> = ConcurrentHashMap()
) {
    /** source.getVariable()：优先读 setVariable 写入的值（变量桥接语义） */
    fun getVariable(): String = store["variable"] ?: variable
    fun setVariable(v: String) { store["variable"] = v }

    /** v0.4.65：null 值不再写入 ConcurrentHashMap（NPE），按删除处理 */
    fun put(k: String?, v: String?) {
        if (k == null) return
        if (v == null) store.remove(k) else store[k] = v
    }
    fun remove(k: String?) {
        if (k != null) store.remove(k)
    }
    fun get(k: String?): String? = k?.let { store[it] }

    /** v0.4.24：source.getKey()/source.key——书源 URL 井号后的备用地址（Legado 语义）。
     *  无忧/网书/夜寒等源 searchUrl 以 source.key 为真实搜索域（书源 URL 是展示壳）。 */
    fun getKey(): String = store["key"] ?: keyFallback
    fun setKey(v: String) { store["key"] = v }

    /** key 兜底：从 baseUrl 变量提取 # 后段（searchOne 阶段已注入 key） */
    private val keyFallback: String
        get() = currentRuleEval.get()?.vars?.get("bookSourceKey") as? String ?: ""
}


/** v0.4.24：cookie 全局对象（夜寒书库族 `cookie.removeCookie(url)` / `cookie.getCookie(url)`） */
class JsCookie {
    fun getCookie(url: String?): String? = Http.cookiesOf(url)
    fun removeCookie(url: String?) = Http.clearCookies(url)
    fun setCookie(url: String?, value: String?) = Http.setCookie(url, value)
}


/**
 * v0.4.25：WebView 同步执行桥（java.webView(html, url, script) 的等价实现）。
 * 8140 爱看吧型源：在 WebView 里跑同步 XHR 取正文（script 完成值即结果）。
 * 实现：JS 线程 post 到主线程 → WebView loadDataWithBaseURL + evaluateJavascript
 * → CountDownLatch 等回调（IO 线程阻塞不卡主线程，无死锁）。
 * 主线程隐藏 WebView 复用（WeakReference 防泄漏）。
 */
object WebViewBridge {
    @Volatile
    var ctx: android.content.Context? = null

    private val webViewRef = AtomicReference<java.lang.ref.WeakReference<android.webkit.WebView>?>(null)

    /** v0.4.65：单次桥调用预算——脚本/HTML 过大直接拒绝，避免主线程长时间卡住 */
    private const val MAX_HTML_CHARS = 2_000_000
    private const val MAX_SCRIPT_CHARS = 200_000

    fun run(html: String, url: String?, script: String): String? {
        val c = ctx ?: return null
        if (html.length > MAX_HTML_CHARS || script.length > MAX_SCRIPT_CHARS) return null
        // v0.4.65：baseUrl 只允许 http/https/about:blank——旧版可传 file://，配合
        // JS 即可读取 /data/data 下任意可读文件并回传到脚本结果里。
        val safeBase = url?.trim()?.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true) ||
                it == "about:blank"
        } ?: "about:blank"
        val latch = java.util.concurrent.CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val wv = ensureWebView(c)
                wv.loadDataWithBaseURL(safeBase, html, "text/html", "utf-8", null)
                wv.evaluateJavascript(script) { value ->
                    // evaluateJavascript 返回 JSON 字符串（"..."带引号）——剥引号
                    resultRef.set(value?.removeSurrounding("\""))
                    latch.countDown()
                }
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        return resultRef.get()
    }

    private fun ensureWebView(c: android.content.Context): android.webkit.WebView {
        webViewRef.get()?.get()?.let { if (it.context !== c) { /* 跨 Activity 复用降级为重建 */ } }
        val existing = webViewRef.get()?.get()
        if (existing != null) return existing
        val wv = android.webkit.WebView(c)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        // v0.4.65：关掉本地文件/内容提供器访问，只留网络资源
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        wv.settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        wv.settings.allowUniversalAccessFromFileURLs = false
        // 禁止 JS 新开窗口/弹窗，也不注册任何 @JavascriptInterface
        wv.settings.javaScriptCanOpenWindowsAutomatically = false
        wv.settings.setSupportMultipleWindows(false)
        wv.webChromeClient = android.webkit.WebChromeClient()
        wv.isFocusable = false
        wv.layoutParams = android.widget.FrameLayout.LayoutParams(1, 1)
        webViewRef.set(java.lang.ref.WeakReference(wv))
        return wv
    }
}

// ---------------- 列表规则（bookList / chapterList / ruleArticles） ----------------
