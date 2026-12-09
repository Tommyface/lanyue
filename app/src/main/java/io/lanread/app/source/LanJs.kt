package io.lanread.app.source

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.ConcurrentHashMap

/** 全局 JS 桥：java/cache/source 绑定单例（put/get 跨调用持久） */
object LanJs {
    val java: JsExt = JsExt { s ->
        Handler(Looper.getMainLooper()).post {
            LanJs.appCtx?.let { c ->
                Toast.makeText(c, s, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val cache: JsCache = JsCache()

    /**
     * v0.4.65：按源隔离的 source 桥（键 = 书源 / 订阅源 URL）。
     * 旧版全局单例 `LanJs.source` 在聚合搜索并发跑多源时会把 A 源的
     * `source.setVariable/getKey` 串给 B 源，导致搜索结果错乱。
     */
    private val sourceBridges = ConcurrentHashMap<String, JsSource>()

    /** 取某个源独立的 source 桥；key 为空时返回一次性匿名桥（不与其他源共享状态） */
    fun sourceFor(key: String?): JsSource =
        if (key.isNullOrBlank()) JsSource("")
        else sourceBridges.getOrPut(key) { JsSource("") }

    /** 兼容旧调用：匿名桥，无跨源共享语义 */
    @Deprecated("请改用 sourceFor(key) / bindings(key)")
    val source: JsSource get() = sourceFor(null)

    /** toast 回调需要 Context，首次使用时注入 */
    @Volatile
    var appCtx: Context? = null

    fun ensure(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
        // v0.4.25：WebView 桥上下文注入（java.webView 同步执行桥用）
        WebViewBridge.ctx = ctx.applicationContext
    }

    fun bindings(key: String? = null): Map<String, Any> = mapOf(
        "java" to java,
        "cache" to cache,
        "source" to sourceFor(key),
        "cookie" to JsCookie()
    )
}

/** v0.4.65：聚合搜索的并发上限（同时进行的源请求数） */
internal const val SEARCH_CONCURRENCY = 5
