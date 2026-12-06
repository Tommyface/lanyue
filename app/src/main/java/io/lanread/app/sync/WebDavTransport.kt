package io.lanread.app.sync

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

/** ETag 归一化：去掉 `W/` 弱校验前缀和引号，`If-Match` 回传时才不会因为格式不一致而 412。 */
object Etag {
    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.removePrefix("W/").trim().trim('"')
    }
}

/**
 * 从 PROPFIND 的 207 响应里抠出条目路径。
 *
 * 不用 XML 解析器有两个原因：WebDAV 响应的命名空间前缀五花八门（`D:`/`d:`/无前缀），
 * `XmlPullParser` 在纯 JVM 单测里还拿不到（那是 android.xml）；而 href 的提取规则极其简单，
 * 正则足够。真正的语义判断（哪些算澜阅的文件）留给 [WebDavPreflight]。
 */
internal object DavHref {

    private val HREF = Regex("""(?is)<(?:[a-z0-9]+:)?href[^>]*>(.*?)</(?:[a-z0-9]+:)?href>""")

    /**
     * @param baseUrl 配置的根 URL（不带尾斜杠），用于把绝对 href 换成相对路径。
     * @return 相对路径列表，去重、去尾斜杠、不含目录自身。
     */
    fun parse(xml: String, baseUrl: String): List<String> {
        val basePath = runCatching { java.net.URI(baseUrl).rawPath.orEmpty() }.getOrDefault("")
        return HREF.findAll(xml)
            .mapNotNull { match ->
                var raw = match.groupValues[1].trim()
                raw = raw.removePrefix("<![CDATA[").removeSuffix("]]>").trim()
                if (raw.isEmpty()) return@mapNotNull null

                val path = if (raw.startsWith("http://") || raw.startsWith("https://")) {
                    runCatching { java.net.URI(raw).rawPath.orEmpty() }.getOrDefault("")
                } else {
                    raw
                }
                // 路径里的 `+` 是字面量，URLDecoder 会把它当空格，先转义再解码
                val decoded = runCatching {
                    java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
                }.getOrDefault(path)

                var relative = decoded
                if (basePath.isNotEmpty() && relative.startsWith(basePath)) {
                    relative = relative.removePrefix(basePath)
                }
                relative.trim('/').takeIf { it.isNotEmpty() }
            }
            .distinct()
            .toList()
    }
}


/**
 * WebDAV 通用传输层：只负责「把请求发出去并处理限流」这一件事。
 *
 * 与 L1-1 的 [WebDavClient] 的关系：`WebDavClient` 是**单文件**语义（`fetch`/`upload`
 * 固定打一个文件），而 L1-2 要读写任意多个分片，需要 `GET/PUT/DELETE/MKCOL` 任意路径。
 * 所以这里把「节流 + 429/5xx 退避 + 统一鉴权头」抽出来复用，
 * 上层的 [WebDavStore] 只管状态码语义。
 *
 * 为什么不直接把 [WebDavClient] 改造成基于本类：那会牵动 L1-1 已经写死的 8 个测试
 * （MockWebServer 的请求序列断言）。分两步走更稳：
 * L1-2 新增本类，L1-3 处理根目录预检时再把 `WebDavClient` 收敛进来。
 */
class WebDavTransport(
    server: String,
    private val user: String,
    private val pass: String,
    client: OkHttpClient? = null,
    private val throttleMillis: Long = 150L,
    private val maxRetry: Int = 3,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** 根目录 URL，末尾不带斜杠。 */
    val baseUrl: String = server.trim().trimEnd('/')

    private val http: OkHttpClient = client ?: WebDavClient.defaultClient()
    private var lastRequestAt = 0L

    /** 已经确认存在的集合（目录），避免每写一个分片都重复 MKCOL。 */
    private val readyCollections = HashSet<String>()

    fun urlOf(path: String): String {
        val cleaned = path.trim('/')
        return if (cleaned.isEmpty()) baseUrl else "$baseUrl/$cleaned"
    }

    fun newRequest(path: String): Request.Builder =
        Request.Builder()
            .url(urlOf(path))
            .header("Authorization", Credentials.basic(user, pass))

    /**
     * 带节流与退避地执行请求。
     *
     * 429 优先读 `Retry-After`，5xx 指数退避；重试耗尽后把最后一个响应交回调用方，
     * 由调用方按状态码给具体错误 —— 错误信息不能在这个层面被吞掉。
     */
    fun execute(request: Request): Response {
        var attempt = 0
        while (true) {
            throttle()
            val response = try {
                http.newCall(request).execute()
            } catch (e: IOException) {
                throw WebDavException("网络错误：${e.message ?: e.javaClass.simpleName}")
            }
            val code = response.code
            val retryable = code == 429 || code in 500..599
            if (!retryable || attempt >= maxRetry) return response
            val wait = if (code == 429) retryAfterMillis(response) ?: backoff(attempt) else backoff(attempt)
            response.close()
            attempt++
            sleeper(wait)
        }
    }

    /**
     * 逐级ensure 目录存在。
     *
     * `data/books/0000.json` 的父目录是 `data/books`，而 WebDAV 的 MKCOL 不能递归创建，
     * 所以要从 `data` 开始一级一级建。已经建过的记在 [readyCollections] 里，
     * 一次同步最多 2 次 MKCOL（`data`、`data/books`）。
     *
     * MKCOL 的失败一律忽略：405（已存在）、403（根目录只读但子目录可写）都属常见情况，
     * 真正的判断交给随后的 PUT —— 那里失败会给出准确原因。
     */
    fun ensureCollection(dirPath: String) {
        val segments = dirPath.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return
        var current = ""
        for (segment in segments) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (!readyCollections.add(current)) continue
            val request = newRequest(current).method("MKCOL", null).build()
            runCatching { execute(request).close() }
        }
    }

    /** 文件路径的父目录，用于写前建目录。根目录文件返回空串。 */
    fun parentOf(path: String): String {
        val cleaned = path.trim('/')
        val index = cleaned.lastIndexOf('/')
        return if (index <= 0) "" else cleaned.substring(0, index)
    }

    /**
     * 列目录（`PROPFIND` + `Depth: 1`），L1-3 的根目录预检靠它判断「这是不是一个空的专用目录」。
     *
     * 返回值刻意是 `List<String>?`：`null` 表示服务端**不支持列目录**（405/501、或返回了
     * 非 207 的怪响应）。这一步不抛异常 —— 有些网盘（尤其是精简版 WebDAV 网关）只实现
     * GET/PUT/MKCOL/DELETE，列目录直接 501，这时候同步本身是能跑的，不该因此失败。
     * 上层收到 `null` 会退化成「按已知文件名探测」。
     *
     * 404 视为「目录还不存在」，返回空列表：首次同步时这是常态。
     */
    fun propfind(path: String = "", depth: Int = 1): List<String>? {
        val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val request = newRequest(path)
            .method("PROPFIND", body)
            .header("Depth", depth.toString())
            .build()
        execute(request).use { response ->
            when {
                response.code == 207 -> {
                    val xml = response.body?.string().orEmpty()
                    return DavHref.parse(xml, baseUrl)
                }
                response.code == 404 -> return emptyList()
                response.code == 401 || response.code == 403 ->
                    throw WebDavException("网盘鉴权失败（HTTP ${response.code}），请检查账号或应用密码")
                else -> return null
            }
        }
    }

    private fun throttle() {
        val now = clock()
        if (lastRequestAt > 0) {
            val gap = now - lastRequestAt
            if (gap < throttleMillis) sleeper(throttleMillis - gap)
        }
        lastRequestAt = clock()
    }

    private fun retryAfterMillis(response: Response): Long? {
        val raw = response.header("Retry-After") ?: return null
        val seconds = raw.trim().toLongOrNull() ?: return null
        return (seconds * 1000L).coerceIn(0L, MAX_WAIT_MILLIS)
    }

    private fun backoff(attempt: Int): Long = (500L shl attempt).coerceAtMost(MAX_WAIT_MILLIS)

    companion object {
        private const val MAX_WAIT_MILLIS = 8_000L

        /** 只要 `resourcetype`，不要 `displayname`/`getlastmodified`：响应越小，预检越快。 */
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop><d:resourcetype/></d:prop>
</d:propfind>"""
    }
}
