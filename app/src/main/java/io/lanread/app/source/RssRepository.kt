package io.lanread.app.source

import android.content.Context
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.RssPageCacheEntity
import io.lanread.app.data.RssSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** 订阅源仓库：导入 / 分组浏览 / 正文渲染 / 一键导入闭环 */
class RssRepository(
    private val db: AppDatabase,
    private val appCtx: Context,
    private val sourceRepository: SourceRepository
) {
    private val rssDao get() = db.rssSourceDao()

    /** v0.4.67（T-26 cacheFirst）：列表页快照 */
    private val pageCacheDao get() = db.rssPageCacheDao()

    /** 最近一次结果是否来自缓存（loadGroupPage/loadPageByUrl 写，UI 读） */
    @Volatile
    var lastFromCache: Boolean = false

    /**
     * v0.4.67：读 cacheFirst 快照。
     * 过期返回 null（保留行，由写入时统一清理），解码失败顺手删行。
     */
    private suspend fun readCache(
        sourceId: Long,
        groupIndex: Int,
        page: Int,
        now: Long
    ): RssPage? {
        val row = runCatching { pageCacheDao.get(sourceId, groupIndex, page) }.getOrNull() ?: return null
        if (now - row.savedAt > CACHE_TTL_MS) return null
        val cached = runCatching {
            RssSourceParser.json.decodeFromString(RssPage.serializer(), row.payload)
        }.getOrNull()
        if (cached == null) {
            runCatching { pageCacheDao.deleteBySource(sourceId) }
            return null
        }
        return cached.copy(fromCache = true)
    }

    /** v0.4.67：写入快照 + 每源每分组裁剪到 [CACHE_KEEP_PAGES] 页 + 过期清理。空页不缓存。 */
    private suspend fun writeCache(
        sourceId: Long,
        groupIndex: Int,
        page: Int,
        result: RssPage,
        requestUrl: String
    ) {
        if (result.articles.isEmpty()) return
        val now = System.currentTimeMillis()
        runCatching {
            pageCacheDao.put(
                RssPageCacheEntity(
                    sourceId = sourceId,
                    groupIndex = groupIndex,
                    page = page,
                    requestUrl = requestUrl.take(2048),
                    payload = RssSourceParser.json.encodeToString(
                        RssPage.serializer(), result.copy(fromCache = false)
                    ),
                    savedAt = now
                )
            )
            pageCacheDao.pruneGroup(sourceId, groupIndex, CACHE_KEEP_PAGES)
            pageCacheDao.deleteOlderThan(now - CACHE_MAX_AGE_MS)
        }
    }

    /** 最近一次空页原因（loadGroup 写，UI 读拼提示） */
    @Volatile
    var lastEmptyReason: String? = null

    fun sourcesFlow() = rssDao.all()

    // ---------------- 导入 ----------------

    data class ImportResult(val added: Int, val skipped: Int, val error: String?) {
        val summary: String
            get() = when {
                error != null -> error
                added > 0 -> "导入成功：新增 $added 个订阅源" + if (skipped > 0) "，跳过重复/无效 $skipped 个" else ""
                else -> "没有新增（重复或无效订阅源 $skipped 个）"
            }
    }

    suspend fun import(text: String): ImportResult = withContext(Dispatchers.IO) {
        val body = if (text.trim().startsWith("http://") || text.trim().startsWith("https://")) {
            runCatching { Http.get(text.trim()) }.getOrElse {
                return@withContext ImportResult(0, 0, "下载失败：${it.message}")
            }
        } else text
        val list = RssSourceParser.parseText(body)
            .filter { it.sourceName.isNotBlank() && it.sourceUrl.isNotBlank() }
        if (list.isEmpty()) {
            // 防呆：书源 JSON 误导入订阅源（bookSourceUrl 为 Legado 书源独有标志）
            if (body.contains("bookSourceUrl")) {
                return@withContext ImportResult(0, 0, "这是书源（BookSource）格式，请到「书源」页导入")
            }
            return@withContext ImportResult(0, 0, "未解析到订阅源（内容不是 RssSource JSON）")
        }
        var added = 0
        var skipped = 0
        for (s in list) {
            if (rssDao.countByUrl(s.sourceUrl) > 0) {
                skipped++; continue
            }
            rssDao.insert(
                RssSourceEntity(
                    name = s.sourceName,
                    url = s.sourceUrl,
                    group = s.sourceGroup ?: "",
                    enabled = s.enabled ?: true,
                    json = RssSourceParser.json.encodeToString(RssSource.serializer(), s)
                )
            )
            added++
        }
        ImportResult(added, skipped, null)
    }

    suspend fun deleteSource(id: Long) = withContext(Dispatchers.IO) {
        // T-26 cacheFirst：删源级联清快照
        runCatching { pageCacheDao.deleteBySource(id) }
        rssDao.delete(id)
    }

    /**
     * legado://import/auto 闭环：src 指向一份 JSON——自动判别书源 / 订阅源入库。
     * 返回可读结果消息。
     */
    suspend fun importAuto(urlOrJson: String): String = withContext(Dispatchers.IO) {
        val text = if (urlOrJson.trim().startsWith("http")) {
            runCatching { Http.get(urlOrJson.trim()) }.getOrElse {
                return@withContext "一键导入失败：${it.message}"
            }
        } else urlOrJson

        // ① 先按书源判断（bookSourceUrl 为书源独有标志）
        if (text.contains("bookSourceUrl")) {
            val r = sourceRepository.import(text)
            if (r.error != null) return@withContext "书源导入失败：${r.error}"
            return@withContext if (r.added > 0) "书源已入库（新增 ${r.added} 条）"
            else "书源没有新增（重复 ${r.skipped} 条）"
        }
        // ② 再按订阅源判断
        val rr = import(text)
        if (rr.error != null) return@withContext "订阅源导入失败：${rr.error}"
        if (rr.added > 0) return@withContext "订阅源已入库（新增 ${rr.added} 个）"
        // ③ 都不是
        "无法识别的源类型（既非书源也非订阅源）"
    }

    // ---------------- 分组浏览 ----------------

    @Serializable
    data class Article(
        val title: String,
        val link: String,
        val pubDate: String,
        val html: String,         // 预渲染好的正文（articleStyle 决定）
        // v0.4.66（T-26）：loadWithBaseUrl=true 时正文 WebView 的 base URL。
        // null 表示沿用旧行为（about:blank，相对图片/链接不解析）。
        val baseUrl: String? = null
    )

    /** v0.4.66（T-26）：一页列表 + ruleNextPage 解析出的下一页 URL。
     *  v0.4.67：fromCache=true 表示本次结果来自本地快照（cacheFirst）。 */
    @Serializable
    data class RssPage(
        val articles: List<Article>,
        val nextPageUrl: String? = null,
        val pageUrl: String = "",      // 本页实际请求 URL（返回上一页用）
        val fromCache: Boolean = false
    )

    /** 加载某源某分组第 page 页文章列表（含预渲染正文）
     * JS 桥走 LanJs 全局单例：与书源共享变量存（java.put/get）与 cache，
     * 订阅源的 source.getVariable() 即读全局变量。 */
    suspend fun loadGroup(
        sourceId: Long,
        groupIndex: Int,
        page: Int
    ): List<Article> = loadGroupPage(sourceId, groupIndex, page).articles

    /**
     * v0.4.66（T-26）：分组第 page 页——额外返回 ruleNextPage 解析出的下一页 URL。
     * 源未声明 ruleNextPage 时 nextPageUrl 恒为 null，调用方维持旧的 page±1 翻页。
     */
    suspend fun loadGroupPage(
        sourceId: Long,
        groupIndex: Int,
        page: Int,
        forceRefresh: Boolean = false
    ): RssPage = withContext(Dispatchers.IO) {
        LanJs.ensure(appCtx)
        val se = rssDao.byId(sourceId)
        if (se == null) { lastEmptyReason = "订阅源不存在"; return@withContext RssPage(emptyList()) }
        val src = RssSourceParser.parseSingle(se.json)
        if (src == null) { lastEmptyReason = "订阅源解析失败"; return@withContext RssPage(emptyList()) }
        val groups = src.groups()
        if (groupIndex !in groups.indices) {
            lastEmptyReason = "分组索引越界（共 ${groups.size} 个分组，请求第 ${groupIndex + 1} 个）"
            return@withContext RssPage(emptyList())
        }
        val g = groups[groupIndex]

        // T-26 cacheFirst：12h 内直接回本地快照；下拉刷新/强制刷新走网络
        if (src.cacheFirst == true && !forceRefresh) {
            readCache(sourceId, groupIndex, page, System.currentTimeMillis())?.let {
                lastEmptyReason = null
                lastFromCache = true
                return@withContext it
            }
        }
        lastFromCache = false

        val vars = mapOf("page" to page.toString())
        val bindings = LanJs.bindings(se.url)
        val url = Analyzer.evalTemplate(g.urlTemplate, Analyzer.Ctx(""), vars, src.jsLib, bindings)
        if (url.isBlank()) {
            lastEmptyReason = "分组 URL 模板未生成有效 URL"
            return@withContext RssPage(emptyList())
        }
        val built = fetchAndBuild(se, src, url, vars, bindings)
        if (src.cacheFirst == true) writeCache(sourceId, groupIndex, page, built, url)
        built
    }

    /** v0.4.66（T-26）：按 ruleNextPage 给出的 URL 直接加载一页（不再套分组模板）。
     *  v0.4.67：cacheFirst 源同样按 (源, 分组, 页码) 落快照。 */
    suspend fun loadPageByUrl(
        sourceId: Long,
        groupIndex: Int,
        pageUrl: String,
        page: Int,
        forceRefresh: Boolean = false
    ): RssPage = withContext(Dispatchers.IO) {
        LanJs.ensure(appCtx)
        val se = rssDao.byId(sourceId)
        if (se == null) { lastEmptyReason = "订阅源不存在"; return@withContext RssPage(emptyList()) }
        val src = RssSourceParser.parseSingle(se.json)
        if (src == null) { lastEmptyReason = "订阅源解析失败"; return@withContext RssPage(emptyList()) }
        if (!isHttpUrl(pageUrl)) {
            lastEmptyReason = "下一页 URL 非法"
            return@withContext RssPage(emptyList())
        }
        if (src.cacheFirst == true && !forceRefresh) {
            readCache(sourceId, groupIndex, page, System.currentTimeMillis())?.let {
                lastEmptyReason = null
                lastFromCache = true
                return@withContext it
            }
        }
        lastFromCache = false
        val vars = mapOf("page" to page.toString())
        val built = fetchAndBuild(se, src, pageUrl, vars, LanJs.bindings(se.url))
        if (src.cacheFirst == true) writeCache(sourceId, groupIndex, page, built, pageUrl)
        built
    }

    /**
     * v0.4.21 订阅源搜索：按源 searchUrl 模板（注入 key/searchKey/变量）请求 + 复用解析链。
     * 933 型 `/vodsearch/...?wd={{String(source.variable)}}`：source 绑临时 JsSource（variable=关键词），
     * 不碰全局变量存；yck 型 `{{key}}` 直取 vars。无 searchUrl 的源返回 null（UI 提示）。
     */
    suspend fun searchSource(
        sourceId: Long,
        keyword: String,
        page: Int = 1
    ): List<Article>? = withContext(Dispatchers.IO) {
        LanJs.ensure(appCtx)
        val se = rssDao.byId(sourceId) ?: return@withContext null
        val src = RssSourceParser.parseSingle(se.json) ?: return@withContext null
        val tpl = src.searchUrl ?: return@withContext null
        if (keyword.isBlank()) return@withContext null

        val vars = mapOf(
            "key" to keyword,
            "searchKey" to keyword,
            "page" to page.toString(),
            "baseUrl" to se.url,
            "sourceKey" to keyword
        )
        // source 绑临时桥：variable=关键词（{{source.variable}} 型模板），写入不影响全局存
        // v0.4.65：source 临时桥同时带上 cookie 桥（旧版漏了，{{cookie.xxx}} 模板全部取空）
        val bindings = mapOf(
            "java" to LanJs.java,
            "cache" to LanJs.cache,
            "source" to Analyzer.JsSource(keyword),
            "cookie" to Analyzer.JsCookie()
        )
        val url = Analyzer.evalTemplate(tpl, Analyzer.Ctx(""), vars, src.jsLib, bindings)
        if (url.isBlank() || !url.startsWith("http") && !url.startsWith("/")) {
            lastEmptyReason = "searchUrl 模板未生成有效 URL"
            return@withContext emptyList()
        }
        fetchAndBuild(se, src, url, vars, bindings).articles
    }

    /** 公共链路（v0.4.21 抽出）：请求 → ruleArticles 解析 → 0 条时镜像降级重试 → buildArticles */
    private fun fetchAndBuild(
        se: io.lanread.app.data.RssSourceEntity,
        src: RssSource,
        url: String,
        vars: Map<String, Any?>,
        bindings: Map<String, Any?>
    ): RssPage {
        lastEmptyReason = null
        val srcHeaders = Http.parseHeaders(src.header)
        val body = try {
            Http.get(url, se.url, srcHeaders)
        } catch (e: Exception) {
            lastEmptyReason = "站点不可达（${e.message?.take(80) ?: e.javaClass.simpleName}）"
            ""
        }
        // baseUri 用实际请求 URL（bhost 活镜像）：旧版用 se.url（yck 源里是死域名 yckgo.top），
        // 相对 href 经 absUrl 拼出死链 → 一键导入 URL 残缺/不可达
        var items = Analyzer.getItems(body, url, src.ruleArticles)

        // 镜像降级重试（v0.4.13）：部分镜像 HEAD 200 伪活但 GET 深路径回壳页（实测 yck.email），
        // 解析 0 条时从 jsLib 提取候选域名逐个替换 host 重试，出内容即用
        if (items.isEmpty() && body.isNotBlank()) {
            // v0.4.65：镜像重试收紧——
            // 1) 候选必须是 jsLib 里出现的合法公网域名（拒绝 IP/内网/带端口/畸形串）；
            // 2) 最多 3 台，单台 4s、整体 8s 预算。旧版取 5 台且每台沿用 10s 连接 + 20s 读，
            //    弱网下最坏要等约 150s 才回到空列表。
            val urlHost = UriHost(url)
            val mirrorHosts = Regex("https?://([A-Za-z0-9.-]+)")
                .findAll(src.jsLib ?: "")
                .map { it.groupValues[1] }
                .filter { isPlausibleMirrorHost(it, urlHost) }
                .distinct()
                .take(MIRROR_MAX_CANDIDATES)
            val deadline = System.currentTimeMillis() + MIRROR_TOTAL_BUDGET_MS
            for (mh in mirrorHosts) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining < 1_000L) break
                val altUrl = swapHost(url, mh) ?: continue
                val altBody = runCatching {
                    Http.getShort(
                        altUrl, se.url, srcHeaders,
                        minOf(remaining, MIRROR_SINGLE_TIMEOUT_MS)
                    )
                }.getOrNull() ?: continue
                if (altBody.length > body.length) {
                    val altItems = Analyzer.getItems(altBody, altUrl, src.ruleArticles)
                    if (altItems.isNotEmpty()) {
                        // bhost() 缓存纠正（v0.4.14）：重试成功的镜像写回 JS cache 的
                        // working_host，renderArticle 里 {{bhost()}} 生成的一键导入
                        // URL 才会指向真正服务内容的镜像（而非伪活的那台）
                        runCatching {
                            (bindings["cache"] as? Analyzer.JsCache)?.let { c ->
                                c.putMemory("working_host", "https://$mh")
                                c.putMemory(
                                    "host_expire",
                                    (System.currentTimeMillis() + 300000L).toString()
                                )
                            }
                        }
                        return buildArticles(src, altItems, altUrl, vars, bindings, body = altBody)
                    }
                }
            }
        }
        // v0.4.24：singleUrl 型源兜底——源没有 ruleArticles（煎蛋/优设/Acg17 等整站单页形态），
        // Legado 语义是源首页即一篇内容（WebView 渲染原网页）。列表产单篇「打开源网页」，
        // 文章页正文为空时 WebView 直接加载原页（RssArticleScreen 现有行为）。
        if (items.isEmpty() && (src.singleUrl == true || src.ruleArticles.isNullOrBlank())) {
            val title = src.sourceName.ifBlank { "源网页" }
            if (url.isNotBlank() && url.startsWith("http")) {
                lastEmptyReason = "singleUrl 源：直接打开原网页"
                return RssPage(
                    listOf(Article(title, url, "", "<p>（singleUrl 源——点击将打开原网页）</p>")),
                    pageUrl = url
                )
            }
        }
        // v0.4.34：解析到 0 条且非 singleUrl 时设置具体原因（旧版 lastEmptyReason 保持 null → UI 显示笼统提示）
        if (items.isEmpty() && body.isNotBlank()) {
            lastEmptyReason = "ruleArticles 解析到 0 条（页面有内容但规则不匹配，或站点结构变化）"
        } else if (items.isEmpty() && body.isBlank()) {
            lastEmptyReason = "页面内容为空（站点不可达或返回空页）"
        }
        return buildArticles(src, items, url, vars, bindings, body = body)
    }

    /**
     * v0.4.66（T-26）：ruleNextPage 求值。
     * 规则（CSS/XPath/@js）在列表页 Document 上执行；返回 null = 无下一页。
     * 失败不抛异常，按末页处理，并在 lastEmptyReason 留排障线索。
     */
    private fun nextPageUrlOf(
        src: RssSource,
        body: String,
        pageUrl: String,
        vars: Map<String, Any?>,
        bindings: Map<String, Any?>
    ): String? {
        val rule = src.ruleNextPage?.takeIf { it.isNotBlank() } ?: return null
        if (body.isBlank()) return null
        val raw = runCatching {
            Analyzer.getString(rule, Analyzer.Ctx(body), vars, src.jsLib, bindings)
        }.getOrNull()?.trim().orEmpty()
        if (raw.isBlank()) return null
        return resolveNextPageUrl(raw, pageUrl, src)
    }

    private fun UriHost(u: String): String =
        Regex("https?://([A-Za-z0-9.-]+)").find(u)?.groupValues?.get(1) ?: ""

    /** 把 URL 的 host 换成指定域名（scheme 保持原样） */
    private fun swapHost(u: String, host: String): String? {
        val m = Regex("(https?://)([A-Za-z0-9.-]+)(/.*)?").find(u) ?: return null
        return m.groupValues[1] + host + m.groupValues[3]
    }

    private fun buildArticles(
        src: RssSource,
        items: List<Analyzer.Ctx>,
        baseUri: String,
        vars: Map<String, Any?>,
        bindings: Map<String, Any?>,
        body: String
    ): RssPage {
        // v0.4.66（T-26）：loadWithBaseUrl=true → 正文以本页实际 URL 为 base，
        // 相对图片/链接可解析；false/null 维持旧行为（base=null）。
        val pageBase = htmlBase(src.loadWithBaseUrl, baseUri)
        val out = ArrayList<Article>(items.size)
        for (item in items) {
            val title = Analyzer.getString(src.ruleTitle, item, vars, src.jsLib, bindings)?.trim() ?: ""
            if (title.isBlank()) continue
            val link = Analyzer.getString(src.ruleLink, item, vars, src.jsLib, bindings)?.trim() ?: ""
            val pubDate = Analyzer.getString(src.rulePubDate, item, vars, src.jsLib, bindings)?.trim() ?: ""
            val html = renderArticle(src, item, vars, bindings)
            out.add(Article(title, link, pubDate, html, pageBase))
        }
        return RssPage(out, nextPageUrlOf(src, body, baseUri, vars, bindings), baseUri)
    }

    /** 在列表项上下文渲染正文（ruleDescription 模板 + style 注入） */
    private fun renderArticle(
        src: RssSource,
        item: Analyzer.Ctx,
        vars: Map<String, Any?>,
        bindings: Map<String, Any?>
    ): String {
        val desc = src.ruleDescription?.let {
            Analyzer.getString(it, item, vars, src.jsLib, bindings)
        } ?: ""
        // v0.4.65：外部内容净化——ruleDescription 结果直接拼进 WebView（JS 开启）的 HTML，
        // 站点侧注入的 <script>/onerror/javascript: 会拿到 WebView 里的 JS 桥能力。
        // v0.4.65（T-26）：articleStyle 语义接通——0=纯文本，1/空=按 HTML 渲染。
        // 旧版忽略该字段，纯文本源里的 Markdown 标记/尖括号会被当标签吞掉。
        val safeDesc = if (src.articleStyle == 0) {
            desc.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\n", "<br>")
        } else {
            sanitizeArticleHtml(desc)
        }
        val css = src.style ?: ""
        val styleBlock = if (css.isBlank()) "body{padding:12px;font-size:15px;line-height:1.7;word-break:break-all;}"
        else "body{padding:12px;font-size:15px;line-height:1.7;word-break:break-all;}\n$css"
        return buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<style>").append(styleBlock).append("</style></head><body>")
            append(safeDesc.ifBlank { "<p>（正文规则未提取到内容）</p>" })
            append("</body></html>")
        }
    }

    // ---------------- v0.4.20 视频订阅源 ----------------

    /** 最近一次视频页空原因（videoArticle 写，UI 读拼提示） */
    @Volatile
    var lastVideoError: String? = null

    /**
     * 视频详情页内容（ruleContent）：拉取条目原网页 HTML，在其上下文执行 ruleContent
     * （视频源自绘播放器页，如 933 国产黑料：hls.js 播放器 + source.get 轮询注入）。
     * 失败回退普通 WebView 直接加载原网页。
     */
    suspend fun videoArticle(sourceId: Long, link: String): String? = withContext(Dispatchers.IO) {
        LanJs.ensure(appCtx)
        val se = rssDao.byId(sourceId) ?: run { lastVideoError = "订阅源不存在"; return@withContext null }
        val src = RssSourceParser.parseSingle(se.json) ?: run { lastVideoError = "订阅源解析失败"; return@withContext null }
        val rule = src.ruleContent ?: run { lastVideoError = "无 ruleContent 规则"; return@withContext null }
        val headers = Http.parseHeaders(src.header)
        val absLink = Http.absUrl(se.url, link)
        val body = runCatching { Http.get(absLink, se.url, headers) }.getOrNull() ?: run {
            lastVideoError = "原网页请求失败：${absLink.take(80)}"
            return@withContext null
        }
        val vars = mapOf("baseUrl" to absLink, "page" to "1", "result" to body)
        // ruleContent 整段执行（@js:/<js> 短路已内置），result 变量注入原网页 HTML
        Analyzer.lastJsError = null
        val html = Analyzer.getString(rule, Analyzer.Ctx(body), vars, src.jsLib, LanJs.bindings(se.url))
        if (html.isNullOrBlank()) {
            val jsErr = Analyzer.lastJsError
            lastVideoError = if (jsErr != null && jsErr != "完成值为 null（无异常抛出）") {
                "ruleContent 脚本错误：$jsErr"
            } else {
                "ruleContent 返回空（视频流提取失败，可能需登录或页面结构变化）"
            }
            return@withContext null
        }
        lastVideoError = null
        html
    }

    /** 视频列表条目封面（ruleImage）：Article 无封面字段，暂供 UI 后续扩展 */
    fun articleImageRule(src: RssSource): String? = src.ruleImage

    companion object {
        /** v0.4.67（cacheFirst）：快照新鲜期 12 小时 */
        const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L

        /** v0.4.67（cacheFirst）：每源每分组最多保留页数 */
        const val CACHE_KEEP_PAGES = 20

        /** 过期快照兜底清理：7 天 */
        private const val CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

        internal fun isHttpUrl(u: String): Boolean =
            u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)

        /** loadWithBaseUrl 生效时的 WebView base（非法 URL 一律 null，保持旧行为） */
        internal fun htmlBase(loadWithBaseUrl: Boolean?, pageUrl: String): String? =
            if (loadWithBaseUrl == true && pageUrl.isNotBlank() && isHttpUrl(pageUrl)) pageUrl else null

        /**
         * ruleNextPage 求值结果 → 规范化下一页 URL。
         * 只接受 http(s)；同 host 或源文件声明过的 host；拒绝私网/环回/IP 字面量；同页视为末页。
         */
        internal fun resolveNextPageUrl(raw: String?, pageUrl: String, src: RssSource): String? {
            val value = raw?.trim().orEmpty()
            if (value.isBlank()) return null
            // 相对路径按本页 URL 解析（URI.resolve 能正确处理 path/query；失败再退回 absUrl）
            val abs = runCatching { java.net.URI(pageUrl).resolve(value).toString() }
                .getOrDefault(Http.absUrl(pageUrl, value))
            if (!isHttpUrl(abs)) return null
            if (!isAllowedNextHost(abs, pageUrl, src)) return null
            return abs.takeIf { it != pageUrl }
        }

        /**
         * 下一页主机白名单：同 host，或源文件（sourceUrl/jsLib）里出现过的镜像 host。
         * 拒绝 localhost、私网、IP 字面量，避免源驱动内网探测。
         */
        internal fun isAllowedNextHost(candidate: String, pageUrl: String, src: RssSource): Boolean {
            val host = hostOf(candidate)
            if (host.isBlank()) return false
            if (host == "localhost" || host.endsWith(".local")) return false
            if (host.none { it == '.' }) return false
            if (host.all { it.isDigit() || it == '.' }) return false
            if (host.contains(':') || host.startsWith("[") || host.endsWith("]")) return false
            if (Regex("^(10|127)\\.\\d+\\.\\d+\\.\\d+$").matches(host)) return false
            if (Regex("^192\\.168\\.\\d+\\.\\d+$").matches(host)) return false
            if (Regex("^172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+$").matches(host)) return false
            if (Regex("^169\\.254\\.\\d+\\.\\d+$").matches(host)) return false
            if (host == hostOf(pageUrl)) return true
            val declaredHosts = Regex("https?://([A-Za-z0-9.-]+)")
                .findAll((src.sourceUrl ?: "") + "\n" + (src.jsLib ?: ""))
                .map { it.groupValues[1].lowercase() }
                .toSet()
            return host in declaredHosts
        }

        private fun hostOf(u: String): String =
            Regex("https?://([A-Za-z0-9.\\-]+)").find(u)?.groupValues?.get(1)?.lowercase() ?: ""
    }
}

/** v0.4.65：镜像重试预算——最多 3 台候选，单台 4s，整体不超过 8s */
private const val MIRROR_MAX_CANDIDATES = 3
private const val MIRROR_SINGLE_TIMEOUT_MS = 4_000L
private const val MIRROR_TOTAL_BUDGET_MS = 8_000L

/**
 * v0.4.65：镜像候选白名单——只接受 jsLib 里出现的常规公网域名。
 * 旧实现从 jsLib 任意抓 `https?://xxx` 就当镜像，`http://127.0.0.1:8080`、
 * `http://10.x`、`https://192.168.x` 之类也会被请求，等于让源文件驱动内网探测。
 */
private fun isPlausibleMirrorHost(host: String?, sourceHost: String): Boolean {
    val h = host?.trim()?.lowercase() ?: return false
    if (h.isBlank() || h == sourceHost) return false
    if (h == "localhost" || h.endsWith(".local")) return false
    if (h.none { it == '.' }) return false
    // 纯 IPv4 / IPv6 字面量直接拒绝
    if (h.all { it.isDigit() || it == '.' }) return false
    if (h.contains(':') || h.startsWith("[") || h.endsWith("]")) return false
    // 常规域名：字母数字 + 连字符 + 点，且每段非空
    val segs = h.split('.')
    if (segs.any { it.isEmpty() || it.startsWith("-") || it.endsWith("-") }) return false
    if (!segs.all { seg -> seg.all { it.isLetterOrDigit() || it == '-' } }) return false
    // 内网/环回网段
    if (Regex("^(10|127)\\.\\d+\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^192\\.168\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^169\\.254\\.\\d+\\.\\d+$").matches(h)) return false
    return true
}

/**
 * v0.4.65：订阅源正文净化——去脚本/内嵌框架/事件属性/javascript: 链接。
 * 只做"去危险能力"，不剥正常排版标签（这些源靠 HTML 排版，剥净会毁版式）。
 */
private fun sanitizeArticleHtml(html: String): String {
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
