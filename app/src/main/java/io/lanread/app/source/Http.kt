package io.lanread.app.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 网络层：统一 UA、编码嗅探（UTF-8/GBK 家族自动兼容）、相对 URL 拼接、
 * 源自定义请求头（Legado header 字段）、连接级自动重试、强制 HTTP/1.1。
 *
 * 强制 HTTP/1.1（v0.4.9）：部分 CDN/防护会对 HTTP/2 或非浏览器 TLS 指纹直接
 * RST 连接（真机 Connection reset），HTTP/1.1 + 重试可绕过其中大部分。
 *
 * v0.4.22：全局 Cookie 会话（内存）——燃文等源「首页取令牌 → POST 搜索」要求
 * 首页下发的 cookie 跟随后续请求，无 cookie 会被判为机器人（搜索太频繁/验证页）。
 */
object Http {

    /** 域名 → cookie 列表（内存全局会话；进程存活期有效） */
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(true)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                val hostKey = url.host.lowercase()
                val bucket = cookieStore.getOrPut(hostKey) { mutableListOf() }
                synchronized(bucket) {
                    for (c in cookies) {
                        bucket.removeAll { it.name == c.name }
                        bucket.add(c)
                    }
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                val hostKey = url.host.lowercase()
                val bucket = cookieStore[hostKey] ?: return emptyList()
                synchronized(bucket) {
                    val now = System.currentTimeMillis()
                    bucket.removeAll { it.expiresAt < now }
                    return bucket.toList()
                }
            }
        })
        .build()

    const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    /** 最近响应头透出（JsExt.ResponseWrap.headers 用，v0.4.24）
     *  v0.4.65：改为线程本地——并发多源时不再互相覆盖；lastHeaders 仅作最后兜底。 */
    @Volatile
    var lastHeaders: Map<String, List<String>> = emptyMap()
        internal set

    private val threadHeaders = ThreadLocal<Map<String, List<String>>>()

    /** 当前线程最近一次响应头（JS 与请求同线程，取到的是本次请求的头） */
    fun headers(): Map<String, List<String>> = threadHeaders.get() ?: lastHeaders

    private fun publishHeaders(h: Map<String, List<String>>) {
        threadHeaders.set(h)
        lastHeaders = h
    }

    /** v0.4.65：在途请求登记——用户取消搜索时调用 [cancelAllCalls] 立即中断网络等待 */
    private val activeCalls = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<okhttp3.Call, Boolean>()
    )

    fun cancelAllCalls() {
        for (c in activeCalls.toList()) runCatching { c.cancel() }
        activeCalls.clear()
    }

    /** v0.4.24：JS 侧 cookie 管理（cookie.removeCookie/getCookie/setCookie 桥） */
    fun clearCookies(url: String?) {
        if (url.isNullOrBlank()) return
        val host = hostOf(url) ?: return
        cookieStore.remove(host)
    }

    fun setCookie(url: String?, value: String?) {
        if (url.isNullOrBlank() || value.isNullOrBlank()) return
        val host = hostOf(url) ?: return
        // v0.4.65：cookie 值里的换行/控制字符会让 Cookie.Builder 抛 IllegalArgumentException，
        // 直接把整条规则求值打断。这里先清洗，再整体 try/catch 兜底（非法 cookie 只丢不崩）。
        val safe = value.filter { it.code in 0x20..0x7e || it.code > 0x7f }
        if (safe.isBlank()) return
        runCatching {
            val cookie = Cookie.Builder().domain(host).name("manual").value(safe).build()
            val bucket = cookieStore.getOrPut(host) { mutableListOf() }
            synchronized(bucket) {
                bucket.removeAll { it.name == "manual" }
                bucket.add(cookie)
            }
        }
    }

    fun cookiesOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val host = hostOf(url) ?: return null
        val bucket = cookieStore[host] ?: return null
        synchronized(bucket) {
            return bucket.joinToString("; ") { "${it.name}=${it.value}" }.ifBlank { null }
        }
    }

    /** v0.4.65：host 归一化——去掉端口（:8080 / :20608），保留 IPv6 方括号形态。
     * 旧实现把 `host:port` 整体当 key，带端口的站点永远取不到自己写的 cookie。 */
    private fun hostOf(url: String): String? {
        val m = Regex("https?://([^/?#]+)").find(url) ?: return null
        var authority = m.groupValues[1].substringAfter('@').lowercase()
        authority = when {
            authority.startsWith("[") -> authority.substringBefore(']') + "]"
            else -> authority.substringBefore(':')
        }
        return authority.ifBlank { null }
    }

    fun get(url: String): String = get(url, null, null)

    fun get(url: String, baseUrl: String?): String = get(url, baseUrl, null)

    /**
     * Legado 请求选项（v0.4.17）：searchUrl 形如 `URL,{"method":"POST","body":"k=v&...","headers":{...},"charset":"gbk"}`。
     * 解析尾部逗号后的 JSON 选项；无选项时为普通 GET。
     */
    data class ReqOpts(
        val method: String = "GET",
        val body: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val charset: String? = null
    )

    fun parseReqOpts(urlWithOpts: String): Pair<String, ReqOpts> {
        val t = urlWithOpts.trim()
        val comma = findOptsComma(t)
        if (comma < 0) return t to ReqOpts()
        val urlPart = t.substring(0, comma).trim()
        val optsRaw = t.substring(comma + 1).trim()
        if (!optsRaw.startsWith("{")) return t to ReqOpts()
        return try {
            val el = Json.parseToJsonElement(optsRaw)
            val o = el as? JsonObject ?: return t to ReqOpts()
            val method = (o["method"] as? JsonPrimitive)?.content?.uppercase() ?: "GET"
            val body = (o["body"] as? JsonPrimitive)?.content
            val headers = LinkedHashMap<String, String>()
            (o["headers"] as? JsonObject)?.forEach { (k, v) ->
                (v as? JsonPrimitive)?.let { p -> headers[k] = p.content }
            }
            val charset = (o["charset"] as? JsonPrimitive)?.content
            urlPart to ReqOpts(method, body, headers, charset)
        } catch (e: Exception) {
            t to ReqOpts()
        }
    }

    /** 顶层逗号且其后是 { 才当作选项分隔（避免 URL 查询串逗号误切） */
    private fun findOptsComma(t: String): Int {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in t.indices) {
            val c = t[i]
            when {
                esc -> esc = false
                c == '\\' && inStr -> esc = true
                c == '"' -> inStr = !inStr
                !inStr && (c == '{' || c == '[') -> depth++
                !inStr && (c == '}' || c == ']') -> depth--
                !inStr && c == ',' && depth == 0 -> {
                    // 逗号后（跳过空白）必须是 { 才算选项起点
                    var j = i + 1
                    while (j < t.length && t[j].isWhitespace()) j++
                    if (j < t.length && t[j] == '{') return i
                }
            }
        }
        return -1
    }

    /** 带 baseUrl 与源自定义头的 GET；连接级失败（reset/超时）自动重试一次 */
    fun get(url: String, baseUrl: String?, headers: Map<String, String>?): String {
        val (target, opts) = parseReqOpts(url)
        return fetch(target, baseUrl, headers, opts)
    }

    /** v0.4.22：显式选项请求（java.post 直调：POST/body/headers 已解析好） */
    fun get(url: String, baseUrl: String?, headers: Map<String, String>?, opts: ReqOpts): String {
        return fetch(url, baseUrl, headers, opts)
    }

    /** POST/GET 通用执行（v0.4.17）：支持源 URL 携带 Legado JSON 选项 */
    /**
     * v0.4.65：带整体超时的 GET（镜像探活用）。
     * OkHttp 的 connect/read 超时是分段的，弱网下"连接 10s + 读 20s"叠加会放大成分钟级等待；
     * callTimeout 按整次调用计时，到点直接失败。
     */
    fun getShort(
        url: String,
        baseUrl: String?,
        headers: Map<String, String>?,
        timeoutMs: Long
    ): String {
        val shortClient = client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .build()
        return fetch(url, baseUrl, headers, ReqOpts(), shortClient)
    }

    private fun fetch(
        url: String,
        baseUrl: String?,
        extraHeaders: Map<String, String>?,
        opts: ReqOpts,
        cli: OkHttpClient = client
    ): String {
        val target = absUrl(baseUrl, url)
        val builder = Request.Builder().url(target).apply {
            header("User-Agent", UA)
            extraHeaders?.forEach { (k, v) -> header(k, v) }
            opts.headers.forEach { (k, v) -> header(k, v) }
        }
        if (opts.method == "POST" && opts.body != null) {
            val ct = opts.headers["Content-Type"] ?: "application/x-www-form-urlencoded"
            builder.post(opts.body.toRequestBody(ct.toMediaType()))
        } else if (opts.method == "POST") {
            builder.post(ByteArray(0).toRequestBody(null))
        }
        val req = builder.build()
        // v0.4.65：只有 GET/HEAD 幂等请求才自动重试。搜索 POST 在弱网下重发一次会拿到
        // 两次响应/触发风控，交由上层决定是否重试。
        val maxAttempts = if (req.method == "GET" || req.method == "HEAD") 2 else 1
        var last: IOException? = null
        for (attempt in 1..maxAttempts) {
            val call = cli.newCall(req)
            activeCalls.add(call)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code} @ $url")
                    // v0.4.24：响应头透出（java.get(url,{}).headers('Location') 族）
                    publishHeaders(resp.headers.toMultimap())
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    val ctype = resp.header("Content-Type") ?: ""
                    val declared = opts.charset
                        ?: Regex("charset=([A-Za-z0-9_\\-]+)", RegexOption.IGNORE_CASE)
                            .find(ctype)?.groupValues?.getOrNull(1)
                    return decode(bytes, declared)
                }
            } catch (e: IOException) {
                last = e
                if (attempt < maxAttempts) Thread.sleep(400)
            } finally {
                activeCalls.remove(call)
            }
        }
        throw last ?: IOException("GET failed @ $url")
    }

    /** 解析 Legado 源 header 字段（JSON 字符串 → 请求头 map） */
    fun parseHeaders(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return null
        return try {
            val el = Json.parseToJsonElement(raw.trim())
            if (el is JsonObject) {
                val m = LinkedHashMap<String, String>()
                for ((k, v) in el) (v as? JsonPrimitive)?.let { p -> m[sanitizeHeaderName(k)] = p.content }
                if (m.isNotEmpty()) m else null
            } else null
        } catch (e: Exception) {
            null
        }
    }

    /** v0.4.23：header 名清洗——源 JSON 里偶见 U+2011 非断连字符（篱笆 "User‑Agent"），
     * OkHttp 直接抛 Unexpected char；统一还原为 ASCII 连字符。 */
    private fun sanitizeHeaderName(name: String): String =
        name.replace('‑', '-').replace('−', '-').replace('‐', '-').replace('–', '-')
            .replace('—', '-').trim()

    /**
     * 相对 URL 补全（v0.4.8）：
     *  - 绝对 http(s) → 原样；"//x" → "https://x"
     *  - "/path" → baseUrl 的 origin + path；"path" → baseUrl 去尾斜杠 + "/path"
     *  - 无 baseUrl 可用时尽力返回（调用方网络层会抛 scheme 错并被 UI 透出）
     */
    fun absUrl(baseUrl: String?, url: String): String {
        val u = url.trim()
        if (u.isEmpty()) return u
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        if (u.startsWith("//")) return "https:$u"
        val b = baseUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return u
        return if (u.startsWith("/")) {
            val schemeEnd = b.indexOf("//") + 2
            val pathStart = b.indexOf('/', schemeEnd)
            (if (pathStart > 0) b.substring(0, pathStart) else b) + u
        } else {
            b.trimEnd('/') + "/" + u
        }
    }

    private fun decode(bytes: ByteArray, declared: String?): String {
        val cs = if (!declared.isNullOrEmpty()) normalize(declared) else sniff(bytes)
        return try {
            String(bytes, charset(cs))
        } catch (e: Exception) {
            String(bytes, Charsets.UTF_8)
        }
    }

    private fun sniff(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "UTF-8"
        val head = String(bytes, 0, minOf(2048, bytes.size), Charsets.ISO_8859_1)
        val m = Regex("charset=[\"']?([A-Za-z0-9_\\-]+)", RegexOption.IGNORE_CASE)
            .find(head)?.groupValues?.getOrNull(1)
        return if (!m.isNullOrEmpty()) normalize(m) else "UTF-8"
    }

    private fun normalize(c: String): String = when (c.lowercase()) {
        "gb2312", "gbk" -> "GB18030"
        "utf8" -> "UTF-8"
        else -> c
    }
}
