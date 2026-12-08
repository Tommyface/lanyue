package io.lanread.app.source

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 全局 JS 桥：java/cache/source 绑定单例（put/get 跨调用持久） */
object LanJs {
    val java: Analyzer.JsExt = Analyzer.JsExt { s ->
        Handler(Looper.getMainLooper()).post {
            LanJs.appCtx?.let { c ->
                Toast.makeText(c, s, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val cache: Analyzer.JsCache = Analyzer.JsCache()

    /**
     * v0.4.65：按源隔离的 source 桥（键 = 书源 / 订阅源 URL）。
     * 旧版全局单例 `LanJs.source` 在聚合搜索并发跑多源时会把 A 源的
     * `source.setVariable/getKey` 串给 B 源，导致搜索结果错乱。
     */
    private val sourceBridges = ConcurrentHashMap<String, Analyzer.JsSource>()

    /** 取某个源独立的 source 桥；key 为空时返回一次性匿名桥（不与其他源共享状态） */
    fun sourceFor(key: String?): Analyzer.JsSource =
        if (key.isNullOrBlank()) Analyzer.JsSource("")
        else sourceBridges.getOrPut(key) { Analyzer.JsSource("") }

    /** 兼容旧调用：匿名桥，无跨源共享语义 */
    @Deprecated("请改用 sourceFor(key) / bindings(key)")
    val source: Analyzer.JsSource get() = sourceFor(null)

    /** toast 回调需要 Context，首次使用时注入 */
    @Volatile
    var appCtx: Context? = null

    fun ensure(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
        // v0.4.25：WebView 桥上下文注入（java.webView 同步执行桥用）
        Analyzer.WebViewBridge.ctx = ctx.applicationContext
    }

    fun bindings(key: String? = null): Map<String, Any> = mapOf(
        "java" to java,
        "cache" to cache,
        "source" to sourceFor(key),
        "cookie" to Analyzer.JsCookie()
    )
}

/** v0.4.65：聚合搜索的并发上限（同时进行的源请求数） */
private const val SEARCH_CONCURRENCY = 5

/** 书源导入 / 聚合搜索 / 目录 / 正文（含漫画源） */
class SourceRepository(
    private val db: AppDatabase,
    private val appCtx: Context? = null,
    private val rssRepo: io.lanread.app.source.RssRepository? = null
) {

    private val sourceDao get() = db.sourceDao()
    private val bookDao get() = db.bookDao()

    /** 最近一次空结果的原因（explorePage 写，UI 读拼提示） */
    @Volatile
    var lastEmptyReason: String? = null

    /** v0.4.22：聚合搜索中逐源失败原因（源名 → 原因；全部源空结果时 UI 透出） */
    @Volatile
    var lastSearchNotes: List<String> = emptyList()

    /** v0.4.65：按源取 JS 绑定——source 桥按源 URL 隔离，并发多源不再互相串变量 */
    private fun jsBindings(sourceKey: String?): Map<String, Any> {
        appCtx?.let { LanJs.ensure(it) }
        return LanJs.bindings(sourceKey)
    }

    fun sourcesFlow() = sourceDao.all()

    data class ImportResult(val added: Int, val skipped: Int, val error: String?) {
        val ok: Boolean get() = error == null
        val summary: String
            get() = when {
                error != null -> error
                added > 0 -> "导入成功：新增 $added 条" + if (skipped > 0) "，跳过重复/无效 $skipped 条" else ""
                else -> "没有新增（重复或无效书源 $skipped 条）"
            }
    }

    suspend fun import(text: String): ImportResult = withContext(Dispatchers.IO) {
        val body = if (text.trim().startsWith("http://") || text.trim().startsWith("https://")) {
            runCatching { Http.get(text.trim()) }.getOrElse {
                return@withContext ImportResult(0, 0, "下载失败：${it.message}")
            }
        } else text
        // v0.4.27：先按书源解析，空列表时再按订阅源解析（933/935 型源导入识别失败根因）
        val bookList = BookSourceParser.parseText(body)
        if (bookList.isEmpty()) {
            val rssList = io.lanread.app.source.RssSourceParser.parseText(body)
            if (rssList.isNotEmpty() && rssRepo != null) {
                val rr = rssRepo.import(body)
                return@withContext ImportResult(rr.added, rr.skipped, rr.error)
            }
            return@withContext ImportResult(0, 0, "未解析到书源或订阅源（内容格式不符）")
        }
        var added = 0
        var skipped = 0
        for (s in bookList) {
            if (s.bookSourceUrl.isBlank() || s.bookSourceName.isBlank()) {
                skipped++; continue
            }
            if (sourceDao.countByUrl(s.bookSourceUrl) > 0) {
                skipped++; continue
            }
            sourceDao.insert(
                SourceEntity(
                    name = s.bookSourceName,
                    url = s.bookSourceUrl,
                    group = s.bookSourceGroup ?: "",
                    enabled = s.enabled ?: true,
                    json = BookSourceParser.json.encodeToString(BookSource.serializer(), s)
                )
            )
            added++
        }
        ImportResult(added, skipped, null)
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        sourceDao.setEnabled(id, enabled)
    }

    suspend fun deleteSource(id: Long) = withContext(Dispatchers.IO) {
        sourceDao.delete(id)
    }

    // ---------------- 搜索 ----------------

    @Serializable
    data class SearchHit(
        val sourceId: Long,
        val sourceName: String,
        val title: String,
        val author: String,
        val bookUrl: String,
        val coverUrl: String = "",
        val latestChapter: String = "",
        val intro: String = "",
        val isComic: Boolean = false,    // bookSourceType == 2
        val kind: String = ""           // 连载状态/分类（如 "连载中$$韩漫"，$$ 分隔）
    )

    /** v0.4.65：取消当前搜索——中断所有在途 HTTP 等待（job.cancel 只能停协程，停不了阻塞 IO） */
    fun cancelSearch() {
        Http.cancelAllCalls()
    }

    /** 一次性搜索（其他调用方用）：等全部完成返回 */
    suspend fun searchAll(keyword: String): List<SearchHit> = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val sources = sourceDao.enabled()
        if (sources.isEmpty()) return@withContext emptyList()
        coroutineScope {
            val notes = Collections.synchronizedList(ArrayList<String>())
            // v0.4.65：并发上限 5——旧版一次性为所有启用源起协程，100+ 源同时打网络
            // 既拖慢整体（带宽/连接池争抢），也容易触发站点风控。
            val gate = Semaphore(SEARCH_CONCURRENCY)
            val hits = sources.map { se ->
                async<List<SearchHit>> {
                    gate.withPermit {
                        runCatching { withTimeoutOrNull(90_000L) { searchOne(se, keyword, notes) } }
                            .getOrElse { emptyList() } ?: emptyList()
                    }
                }
            }.awaitAll().flatten()
            lastSearchNotes = notes.toList()
            sortByMatch(hits, keyword)
        }
    }

    /** v0.4.30：流式搜索——每完成一源即推送累积结果，UI 渐进式显示（不等全部完成） */
    fun searchAllFlow(keyword: String): Flow<List<SearchHit>> = channelFlow {
        appCtx?.let { LanJs.ensure(it) }
        val sources = sourceDao.enabled()
        if (sources.isEmpty()) { send(emptyList()); return@channelFlow }
        val notes = Collections.synchronizedList(ArrayList<String>())
        val hits = mutableListOf<SearchHit>()
        coroutineScope {
            val gate = Semaphore(SEARCH_CONCURRENCY)
            val deferreds = sources.map { se ->
                async<List<SearchHit>>(Dispatchers.IO) {
                    gate.withPermit {
                        runCatching { withTimeoutOrNull(30_000L) { searchOne(se, keyword, notes) } }
                            .getOrElse { emptyList() } ?: emptyList()
                    }
                }
            }
            for (d in deferreds) {
                hits.addAll(d.await())
                send(hits.toList())
            }
        }
        lastSearchNotes = notes.toList()
        send(sortByMatch(hits, keyword))
    }

    /** 匹配度排序：完全匹配 > 前缀匹配 > 包含匹配 > 其他 */
    private fun sortByMatch(hits: List<SearchHit>, keyword: String): List<SearchHit> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return hits
        return hits.sortedByDescending { hit ->
            when {
                hit.title == kw -> 4
                hit.title.startsWith(kw) -> 3
                hit.title.contains(kw) -> 2
                else -> 1
            }
        }
    }

    private fun searchOne(se: SourceEntity, keyword: String, notes: MutableList<String>?): List<SearchHit> {
        val src = BookSourceParser.parseSingle(se.json) ?: return emptyList()
        val rules = src.ruleSearch ?: return emptyList()
        // Legado 标准把 searchUrl 放在顶层（ruleSearch.searchUrl 为旧兼容）
        val searchUrl = src.searchUrl ?: rules.searchUrl ?: return emptyList()
        val isComic = (src.bookSourceType ?: 0) == 2
        val srcHeaders = Http.parseHeaders(src.header)
        // key 传原始关键词（Legado 语义）：JS 脚本内部 String(key) 需要原始值自行编码
        // （OmoFun 等源 encodeURIComponent(String(key))——旧版预编码会导致双重编码搜索失败）；
        // 模板 {{key}} 的替换由 evalTemplate 特判做百分号编码
        // host：书源首页（墨阅等源的 <js> URL 拼接用 host + '/legado/search...'）
        val tplVars = mapOf(
            "key" to keyword,
            "searchKey" to keyword,
            "page" to "1",
            "baseUrl" to se.url,
            "host" to se.url,
            // v0.4.24：书源 URL 井号后的备用地址（source.getKey()/source.key 族源的真实搜索域）
            "bookSourceKey" to se.url.substringAfter("#").ifBlank { se.url }
        )
        val url = Analyzer.evalTemplate(
            searchUrl, Analyzer.Ctx(""), tplVars, src.jsLib, jsBindings(se.url)
        )
        if (url.isBlank()) {
            // v0.4.22：URL 模板/JS 失败不再静默（旧版拿 <js>原文当 URL 去 404）
            notes?.add("${se.name}：搜索 URL 生成失败（${Analyzer.lastJsError?.take(100) ?: "脚本无返回"}）")
            return emptyList()
        }
        // Legado 约定：规则阶段的 baseUrl 是实际请求 URL
        // （漫蛙等源的 bookList 脚本从 baseUrl 里提取 k=/page= 参数）
        val vars = tplVars + mapOf("baseUrl" to url)
        // 模板化 URL（{{Url()}} 动态线路）请求失败不致命：bookList 的 JS 通常自行请求
        val body = runCatching { Http.get(url, se.url, srcHeaders) }.getOrElse { "" }
        // 列表规则（<js>$.list 两段式 / CSS / JSONPath）
        val items = Analyzer.getItems(body, se.url, rules.bookList, vars, src.jsLib, jsBindings(se.url))
        if (items.isEmpty()) {
            val reason = if (body.isBlank()) "请求失败/空响应"
            else if (body.contains("系统安全验证") || body.contains("verify_check") || body.length < 4000)
                "疑似反爬验证页（可重试或换线路）"
            else "未命中（规则不适用或无此书）"
            notes?.add("${se.name}：$reason")
        }
        val hits = ArrayList<SearchHit>()
        for (item in items) {
            val name = Analyzer.getString(rules.name, item, vars, src.jsLib, jsBindings(se.url))?.trim()
            val bookUrl = Analyzer.getString(rules.bookUrl, item, vars, src.jsLib, jsBindings(se.url))?.trim()
            if (name.isNullOrBlank() || bookUrl.isNullOrBlank()) continue
            hits.add(
                SearchHit(
                    sourceId = se.id,
                    sourceName = se.name,
                    title = name,
                    author = Analyzer.getString(rules.author, item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    bookUrl = Http.absUrl(se.url, bookUrl),
                    coverUrl = Http.absUrl(se.url, Analyzer.getString(rules.coverUrl, item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: ""),
                    latestChapter = Analyzer.getString(rules.lastChapter, item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    intro = Analyzer.getString(rules.intro, item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    kind = Analyzer.getString(rules.kind, item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    isComic = isComic
                )
            )
        }
        // 去重：同源同书重复出现时避免列表 key 冲突闪退（Compose 要求 key 唯一）
        return hits.distinctBy { it.sourceId to it.bookUrl }
    }

    /** 入书架结果：existed=true 表示书架上已有（返回既有书 id，未重复入库） */
    data class ShelfResult(val bookId: Long, val existed: Boolean)

    /** 将搜索/发现结果入库：同源+同 URL 已在书架则直接返回既有书（去重） */
    suspend fun addToShelf(hit: SearchHit): ShelfResult = withContext(Dispatchers.IO) {
        // 相对路径兜底补全：以库中书源地址为 base（防止漏网相对链接入书架后打不开）
        val baseUrl = sourceDao.byId(hit.sourceId)?.url
        val absUri = Http.absUrl(baseUrl, hit.bookUrl)
        val existing = bookDao.bySourceAndUri(hit.sourceId, absUri)
        if (existing != null) return@withContext ShelfResult(existing.id, existed = true)
        val id = bookDao.insert(
            BookEntity(
                title = hit.title,
                author = hit.author,
                type = if (hit.isComic) 2 else 1,
                uri = absUri,
                sourceId = hit.sourceId,
                sourceName = hit.sourceName,
                coverUrl = Http.absUrl(baseUrl, hit.coverUrl),
                intro = hit.intro,
                latestChapter = hit.latestChapter
            )
        )
        ShelfResult(id, existed = false)
    }

    // ---------------- 详情 / 目录 / 正文 ----------------

    // ---------------- 发现页 ----------------

    /** 发现页入口分组（exploreUrl 静态解析 或 @js: 动态执行） */
    suspend fun exploreEntries(sourceId: Long): List<ExploreItem> = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        // 动态入口可能逐线探测网络（漫蛙 4 频道 × 5 线路），限时防 UI 长转圈
        withTimeoutOrNull(120_000L) {
        val se = sourceDao.byId(sourceId) ?: return@withTimeoutOrNull emptyList()
        val src = BookSourceParser.parseSingle(se.json) ?: return@withTimeoutOrNull emptyList()
        val raw = src.exploreUrl ?: return@withTimeoutOrNull emptyList()
        if (raw.trim().startsWith("@js:")) {
            // 动态标签：执行 JS（jsLib 前置），返回 JSON 数组
            val js = raw.trim().removePrefix("@js:")
            Analyzer.lastJsError = null
            val ret = Analyzer.runJs(js, mapOf("baseUrl" to se.url, "page" to "1"), src.jsLib, jsBindings(se.url))
            if (ret.isNullOrBlank()) {
                val jsErr = Analyzer.lastJsError
                lastEmptyReason = if (jsErr != null && jsErr != "完成值为 null（无异常抛出）") {
                    "exploreUrl 脚本错误：$jsErr"
                } else {
                    "exploreUrl 脚本无返回（jsLib 执行失败或被沙箱拦截）"
                }
            }
            ExploreUrlParser.parseDynamicJson(ret)
        } else {
            ExploreUrlParser.parseStatic(raw)
        }
        } ?: emptyList()
    }

    /** 发现页某分组第 page 页的书籍列表（复用 ruleExplore 规则链，无 ruleExplore 时回退 ruleSearch） */
    suspend fun explorePage(
        sourceId: Long,
        entryUrlTemplate: String,
        page: Int
    ): List<SearchHit> = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val se = sourceDao.byId(sourceId) ?: return@withContext emptyList()
        val src = BookSourceParser.parseSingle(se.json) ?: return@withContext emptyList()
        // v0.4.33：无 ruleExplore 时回退 ruleSearch（漫画源等只有搜索规则的源也能在发现页显示）
        val exploreRules = src.ruleExplore
        val searchRules = src.ruleSearch
        if (exploreRules == null && searchRules == null) return@withContext emptyList()
        // 统一取字段（两个 Rule 类字段名相同）
        fun r(field: (ExploreRule) -> String?, fallback: (SearchRule) -> String?): String? =
            if (exploreRules != null) field(exploreRules) else searchRules?.let { fallback(it) }
        val isComic = (src.bookSourceType ?: 0) == 2
        val srcHeaders = Http.parseHeaders(src.header)
        val tplVars = mapOf("page" to page.toString(), "baseUrl" to se.url, "bookSourceKey" to se.url.substringAfter("#").ifBlank { se.url })
        val url = Analyzer.evalTemplate(
            entryUrlTemplate, Analyzer.Ctx(""), tplVars, src.jsLib, jsBindings(se.url)
        )
        // 同搜索：规则阶段的 baseUrl 为实际分页 URL（漫娃脚本从中提取 /api/… path 与 tag）
        val vars = tplVars + mapOf("baseUrl" to url)
        var body = ""
        var usedUrl = url
        try {
            body = Http.get(url, se.url, srcHeaders)
        } catch (e: Exception) {
            // v0.4.22：第1页 404 且模板为 {{page}}.html 形态时，站点真实首页是无后缀路径
            // （实测燃文 /xuanhuan/1.html=404 而 /xuanhuan/=200——源的模板对第1页拼错，
            // 属源数据滞后但可自动纠正）；非 404（超时/断连）不降级
            if (page == 1 && url.contains("/1.html")) {
                val fallback = url.replace("/1.html", "/")
                body = runCatching { Http.get(fallback, se.url, srcHeaders) }.getOrElse { "" }
                if (body.isNotBlank()) {
                    usedUrl = fallback
                    lastEmptyReason = "已自动切换首页路径（源模板第 1 页拼错 404）"
                }
            }
            if (body.isBlank()) {
                lastEmptyReason = "入口页请求失败（${e.message?.take(80) ?: e.javaClass.simpleName}），若列表规则含 JS 可自愈"
            }
        }
        val items = Analyzer.getItems(body, usedUrl.takeIf { it.isNotBlank() } ?: se.url, r({ it.bookList }, { it.bookList }), vars, src.jsLib, jsBindings(se.url))
        val hits = ArrayList<SearchHit>()
        for (item in items) {
            val name = Analyzer.getString(r({ it.name }, { it.name }), item, vars, src.jsLib, jsBindings(se.url))?.trim()
            val bookUrl = Analyzer.getString(r({ it.bookUrl }, { it.bookUrl }), item, vars, src.jsLib, jsBindings(se.url))?.trim()
            if (name.isNullOrBlank() || bookUrl.isNullOrBlank()) continue
            hits.add(
                SearchHit(
                    sourceId = se.id,
                    sourceName = se.name,
                    title = name,
                    author = Analyzer.getString(r({ it.author }, { it.author }), item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    bookUrl = Http.absUrl(se.url, bookUrl),
                    coverUrl = Http.absUrl(se.url, Analyzer.getString(r({ it.coverUrl }, { it.coverUrl }), item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: ""),
                    latestChapter = Analyzer.getString(r({ it.lastChapter }, { it.lastChapter }), item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    intro = Analyzer.getString(r({ it.intro }, { it.intro }), item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    kind = Analyzer.getString(r({ it.kind }, { it.kind }), item, vars, src.jsLib, jsBindings(se.url))?.trim() ?: "",
                    isComic = isComic
                )
            )
        }
        // 去重：同源同书重复出现时避免列表 key 冲突闪退（Compose 要求 key 唯一）
        hits.distinctBy { it.sourceId to it.bookUrl }
    }

    /** 发现页可用的启用书源（有 exploreUrl 且 enabledExplore 非 false） */
    suspend fun exploreSources(): List<SourceEntity> = withContext(Dispatchers.IO) {
        val all = sourceDao.enabled()
        all.filter { se ->
            val src = BookSourceParser.parseSingle(se.json)
            src?.exploreUrl?.isNotBlank() == true && (src.enabledExplore ?: true)
        }
    }

    data class BookInfo(
        val tocUrl: String,
        val intro: String,
        val coverUrl: String,
        val lastChapter: String
    )

    /** 详情页诊断：init 输出摘要（为空/异常时 UI 拼进"目录为空"提示，便于定位真机问题） */
    @Volatile
    var lastBookInfoNote: String? = null

    suspend fun bookInfo(sourceId: Long, bookUrl: String): BookInfo? = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val se = sourceDao.byId(sourceId) ?: return@withContext null
        val src = BookSourceParser.parseSingle(se.json) ?: return@withContext null
        val rules = src.ruleBookInfo ?: return@withContext null
        val vars = mapOf("baseUrl" to bookUrl, "page" to "1")
        val srcHeaders = Http.parseHeaders(src.header)
        lastBookInfoNote = null

        // init 规则：执行 JS 得 JSON（对象或字符串），作为字段求值上下文
        val initOut = if (!rules.init.isNullOrBlank()) {
            Analyzer.getString(rules.init, Analyzer.Ctx(""), vars, src.jsLib, jsBindings(se.url))
        } else null
        if (!rules.init.isNullOrBlank() && initOut.isNullOrBlank()) {
            val jsErr = Analyzer.lastJsError
            lastBookInfoNote = if (jsErr != null) "详情规则(init)异常：$jsErr"
            else "详情规则(init)返回空（多为手机网络无法直达源线路，可到书源页-源变量/登录页切换线路后重试）"
        }
        val ctx: Analyzer.Ctx = if (!initOut.isNullOrBlank()) {
            Analyzer.Ctx(initOut)
        } else {
            runCatching { Analyzer.Ctx(Jsoup.parse(Http.get(bookUrl, se.url, srcHeaders), bookUrl)) }
                .getOrElse { Analyzer.Ctx("") }
        }

        fun f(rule: String?): String =
            Analyzer.getString(rule, ctx, vars, src.jsLib, jsBindings(se.url))?.trim() ?: ""

        val info = BookInfo(
            tocUrl = f(rules.tocUrl).ifBlank { bookUrl },
            intro = f(rules.intro),
            coverUrl = f(rules.coverUrl),
            lastChapter = f(rules.lastChapter)
        )
        if (lastBookInfoNote == null && info.tocUrl.isBlank()) {
            lastBookInfoNote = "tocUrl 未提取到（回退详情 URL，目录脚本可能拿不到参数）"
        }
        info
    }

    data class Chapter(val index: Int, val title: String, val url: String)

    /** v0.4.39：最近一次目录空原因（toc 写，UI 读拼提示） */
    @Volatile
    var lastTocNote: String? = null

    suspend fun toc(sourceId: Long, tocUrl: String): List<Chapter> = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val se = sourceDao.byId(sourceId) ?: run { lastTocNote = "书源不存在"; return@withContext emptyList() }
        val src = BookSourceParser.parseSingle(se.json) ?: run { lastTocNote = "书源解析失败"; return@withContext emptyList() }
        val rules = src.ruleToc ?: run { lastTocNote = "无 ruleToc 规则"; return@withContext emptyList() }
        val vars = mapOf("baseUrl" to tocUrl, "page" to "1")
        val srcHeaders = Http.parseHeaders(src.header)

        // v0.4.36：<js> chapterList 也需先抓页面（旧版传空 body → Jsoup.parse(src) 解析空页 → 0 项）
        val chapterListRule = rules.chapterList ?: run { lastTocNote = "无 chapterList 规则"; return@withContext emptyList() }
        val body = runCatching { Http.get(tocUrl, se.url, srcHeaders) }.getOrElse {
            lastTocNote = "目录页请求失败：${it.message?.take(80)}"
            return@withContext emptyList()
        }
        if (body.isBlank()) {
            lastTocNote = "目录页内容为空（站点不可达或反爬）"
            return@withContext emptyList()
        }
        val items = Analyzer.getItems(body, tocUrl, chapterListRule, vars, src.jsLib, jsBindings(se.url))
        if (items.isEmpty()) {
            // v0.4.48：提取 or7BookId + or7Fetch 定义，理解 or7Toc 为何返回空
            val jsLib = src.jsLib ?: ""
            val bookIdIdx = jsLib.indexOf("function or7BookId")
            val fetchIdx = jsLib.indexOf("function or7Fetch")
            val bookIdFunc = if (bookIdIdx >= 0) jsLib.substring(bookIdIdx, (bookIdIdx + 300).coerceAtMost(jsLib.length)) else "not found"
            val fetchFunc = if (fetchIdx >= 0) jsLib.substring(fetchIdx, (fetchIdx + 500).coerceAtMost(jsLib.length)) else "not found"
            lastTocNote = "v0.4.48 or7BookId：\n${bookIdFunc.replace("\n", " ")}\n" +
                "or7Fetch：\n${fetchFunc.replace("\n", " ")}"
            return@withContext emptyList()
        }
        lastTocNote = null
        val list = ArrayList<Chapter>()
        for (item in items) {
            val cu = Analyzer.getString(rules.chapterUrl, item, vars, src.jsLib, jsBindings(se.url))?.trim()
            if (cu.isNullOrBlank()) continue
            val title = Analyzer.getString(rules.chapterName, item, vars, src.jsLib, jsBindings(se.url))?.trim()
                ?: "第${list.size + 1}节"
            list.add(Chapter(list.size, title, cu))
        }
        // 去重：章节数据含重复链接时避免列表 key 冲突闪退
        list.distinctBy { it.url }
    }

    /**
     * 正文：返回文本或 HTML。
     * 漫画源（<js> 产出 <img src=...> 串）原样返回，由阅读器分支渲染图片。
     * v0.4.18：支持 ruleContent.nextContentUrl 自动翻页——正文分页时逐页抓取拼接
     * （漫画源每页若干图、文本源每页一段，均常见），最多 10 页防失控。
     *
     * v0.4.22：chapterUrl 是视频直链（tiktokcdn mp4/ts/m3u8 等）时不抓页面——
     * 源的 content 规则对视频 URL 无意义，Http 404 报「本页没有内容」即用户撞到的现象。
     * 透传标记标记给阅读器走视频占位卡 → 点击播放。
     */
    suspend fun content(sourceId: Long, chapterUrl: String): String = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val se = sourceDao.byId(sourceId) ?: return@withContext ""
        val src = BookSourceParser.parseSingle(se.json) ?: return@withContext ""
        val rule = src.ruleContent?.content ?: return@withContext ""
        val nextRule = src.ruleContent?.nextContentUrl
        val srcHeaders = Http.parseHeaders(src.header)

        var currentUrl = chapterUrl
        val parts = ArrayList<String>()
        var visited = HashSet<String>()
        var pageCount = 0
        // v0.4.22：视频直链章节（漫画源把 mp4/ts/m3u8 混进目录）——产 <video> 标记，
        // 阅读器解析为占位卡点击播放（旧版 Http 抓视频 URL 当 HTML → 404 →「本页没有内容」）
        if (chapterUrl.isVideoDirectLink()) {
            return@withContext "<p><video-src>${Http.absUrl(se.url, chapterUrl)}</video-src></p>"
        }
        while (pageCount < 10 && !visited.contains(currentUrl)) {
            visited.add(currentUrl)
            pageCount++
            val vars = mapOf("baseUrl" to currentUrl, "page" to pageCount.toString())
            val (partHtml, nextUrl) = fetchOnePage(src, rule, nextRule, currentUrl, se.url, srcHeaders, vars)
            if (partHtml.isNotBlank()) parts.add(partHtml)
            if (nextUrl.isNullOrBlank() || nextUrl == currentUrl) break
            currentUrl = Http.absUrl(currentUrl, nextUrl)
        }
        parts.joinToString("\n").replace("&nbsp;", " ").replace("&#160;", " ")
    }

    /** 抓单页正文 + 提取下一页链接（nextContentUrl 规则，相对链接按当前页补全） */
    private fun fetchOnePage(
        src: BookSource,
        rule: String,
        nextRule: String?,
        currentUrl: String,
        srcHome: String,
        srcHeaders: Map<String, String>?,
        vars: Map<String, Any?>
    ): Pair<String, String?> {
        val jsLib = src.jsLib
        val bindings = jsBindings(srcHome)
        val partHtml: String?
        var nextPage: String? = null
        // v0.4.26：<js>/@js: 正文规则 result=原始 HTML 字符串（Legado 语义——8145 群小说
        // qsContent(result) 用正则从 HTML 串提取；传 jsoup Document 会被 Rhino 拒绝
        // String() 转换）。非 JS 规则（@css:/class.xxx）仍走 Element 上下文。
        // v0.4.28：每页只抓一次——旧版 nextContentUrl 提取时二次请求整页，弱网/反爬源
        // 双倍流量易触发验证页导致翻页抓取中断；正文与翻页规则复用同一份 body。
        val body = runCatching { Http.get(currentUrl, srcHome, srcHeaders) }.getOrElse { "" }
        val isJsRule = rule.trim().startsWith("<js>") || rule.trim().startsWith("@js:")
        val isJsonBody = body.trimStart().startsWith("{") || body.trimStart().startsWith("[")
        val ctx = if (isJsRule || isJsonBody) Analyzer.Ctx(body) else Analyzer.Ctx(Jsoup.parse(body, currentUrl))
        // nextContentUrl 规则的 ctx 口径与旧版一致（JSON body 走字符串，否则 jsoup Document）
        val ctxNext = if (isJsonBody) Analyzer.Ctx(body) else Analyzer.Ctx(Jsoup.parse(body, currentUrl))
        partHtml = Analyzer.getString(rule, ctx, vars, jsLib, bindings)
        if (!nextRule.isNullOrBlank()) {
            // nextContentUrl 在当前页 body 上提取（文本/漫画通用），失败即无下一页
            nextPage = try {
                Analyzer.getString(nextRule, ctxNext, vars, jsLib, bindings)?.trim()
            } catch (e: Exception) {
                null
            }
        }
        return (partHtml ?: "") to nextPage
    }

    /**
     * v0.4.19 漫画图片解密管线：对正文 <img> 列表逐图
     * 下载（图片专用 OkHttp：UA/自签证书/HTTP1.1）→ 执行 imageDecode JS（result=图片字节）→
     * 解密结果写临时文件，返回 file:// URL 列表（未配置 imageDecode 或解密失败回退原始 URL）。
     */
    suspend fun decryptImages(sourceId: Long, contentHtml: String): List<String> = withContext(Dispatchers.IO) {
        appCtx?.let { LanJs.ensure(it) }
        val se = sourceDao.byId(sourceId) ?: return@withContext emptyList()
        val src = BookSourceParser.parseSingle(se.json) ?: return@withContext emptyList()
        val decodeRule = src.ruleContent?.imageDecode ?: return@withContext emptyList()
        val urls = ArrayList<String>()
        for (m in Regex("""<img[^>]+src=["']([^"']+)["']""").findAll(contentHtml)) {
            urls.add(m.groupValues[1])
        }
        val out = ArrayList<String>(urls.size)
        val tmpDir = File(appCtx?.cacheDir, "comic-decrypt").apply { mkdirs() }
        for ((i, u) in urls.withIndex()) {
            // 下载原始字节
            val bytes = runCatching {
                imageOkHttp(appCtx).newCall(
                    okhttp3.Request.Builder().url(Http.absUrl(se.url, u))
                        .header("User-Agent", Http.UA).header("Referer", se.url).build()
                ).execute().use { r -> r.body?.bytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                out.add(u)   // 下载失败：回退原始 URL（Coil 直接试）
                continue
            }
            // imageDecode JS：result = 图片字节（Base64 可读形式传入）
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val decoded: ByteArray? = runCatching {
                Analyzer.getString(
                    decodeRule, Analyzer.Ctx(""), mapOf("baseUrl" to u),
                    src.jsLib, jsBindings(se.url) + mapOf("result" to b64)
                )?.let { s ->
                    if (s.isBlank()) null
                    else android.util.Base64.decode(s.trim(), android.util.Base64.DEFAULT)
                }
            }.getOrNull()
            // JS 失败 → 原样（未解密）字节也落盘（比远程 URL 显示更稳）；解密成功 → 解密后字节
            val final = decoded ?: bytes
            val f = File(tmpDir, "img-${System.currentTimeMillis()}-$i.img")
            runCatching { f.writeBytes(final) }
            out.add(if (f.exists()) "file://${f.absolutePath}" else u)
        }
        out
    }

    /** 图片专用 OkHttp：与 LanApp 的 Coil 加载器同口径（自签证书放行 + HTTP/1.1） */
    private fun imageOkHttp(ctx: Context?): okhttp3.OkHttpClient {
        return okhttp3.OkHttpClient.Builder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .sslSocketFactory(looseSsl().first, looseSsl().second)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private fun looseSsl(): Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager> {
        val tm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        }
        val ssl = javax.net.ssl.SSLContext.getInstance("SSL")
        ssl.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), java.security.SecureRandom())
        return ssl.socketFactory to tm
    }

    // ---------------- 换源 ----------------

    data class SwitchResult(val ok: Boolean, val alignedChapter: Int, val error: String?)

    /**
     * 换源：保存旧源进度映射 → 拉取目标源目录 → 按章节标题对齐进度
     * （优先用该源历史映射的 lastChapter，否则按当前章节标题/索引回退）。
     * Book 主记录切到目标源；旧/新源各自留独立映射（每源 lastChapter 独立记录）。
     */
    suspend fun switchBookSource(
        bookId: Long,
        hit: SearchHit,
        currentChapterTitle: String
    ): SwitchResult = withContext(Dispatchers.IO) {
        val refDao = db.bookSourceRefDao()
        val book = bookDao.byId(bookId)
            ?: return@withContext SwitchResult(false, 0, "book not found")
        val baseUrl = sourceDao.byId(hit.sourceId)?.url
        val absUri = Http.absUrl(baseUrl, hit.bookUrl)
        if (book.type != 0) {
            // 旧源映射：记录离开时的章节
            upsertSourceRef(refDao, bookId, book.sourceId, book.uri, book.chapterIndex, currentChapterTitle)
        }
        // 目标源目录（换源对齐要用章节标题）
        val info = runCatching { bookInfo(hit.sourceId, absUri) }.getOrNull()
        val tocUrl = info?.tocUrl ?: absUri
        val targetToc = runCatching { toc(hit.sourceId, tocUrl) }.getOrDefault(emptyList())
        val titles = targetToc.map { it.title }
        if (titles.isEmpty()) {
            return@withContext SwitchResult(false, 0, "toc empty")
        }
        // 目标源之前读过：用该源自己的进度映射；否则按当前章节对齐
        val prior = refDao.byBookAndSource(bookId, hit.sourceId)
        val alignedIdx = if (prior != null) {
            ChapterAlign.align(prior.lastChapterIndex, prior.lastChapterTitle, titles)
        } else {
            ChapterAlign.align(book.chapterIndex, currentChapterTitle, titles)
        }
        bookDao.update(
            book.copy(
                sourceId = hit.sourceId,
                sourceName = hit.sourceName,
                uri = absUri,
                coverUrl = Http.absUrl(baseUrl, hit.coverUrl).ifBlank { book.coverUrl },
                latestChapter = hit.latestChapter.ifBlank { book.latestChapter },
                chapterIndex = alignedIdx,
                page = 0,
                lastReadAt = System.currentTimeMillis()
            )
        )
        upsertSourceRef(refDao, bookId, hit.sourceId, absUri, alignedIdx, titles[alignedIdx])
        SwitchResult(true, alignedIdx, null)
    }

    private suspend fun upsertSourceRef(
        refDao: io.lanread.app.data.BookSourceRefDao,
        bookId: Long,
        sourceId: Long,
        bookUrl: String,
        chapterIndex: Int,
        chapterTitle: String
    ) {
        if (sourceId <= 0) return
        val existing = refDao.byBookAndSource(bookId, sourceId)
        if (existing != null) {
            refDao.update(
                existing.copy(
                    bookUrl = bookUrl,
                    lastChapterIndex = chapterIndex,
                    lastChapterTitle = chapterTitle,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } else {
            refDao.insert(
                io.lanread.app.data.BookSourceRefEntity(
                    bookId = bookId,
                    sourceId = sourceId,
                    bookUrl = bookUrl,
                    lastChapterIndex = chapterIndex,
                    lastChapterTitle = chapterTitle
                )
            )
        }
    }

    /** 换源候选搜索：聚合搜索后剔除当前源（同源同 URL 去重） */
    suspend fun searchForSwitch(keyword: String, excludeSourceId: Long): List<SearchHit> =
        searchAll(keyword).filter { it.sourceId != excludeSourceId }
            .distinctBy { it.sourceId to it.bookUrl }

    suspend fun sourceUrlOf(id: Long): String = sourceDao.byId(id)?.url ?: ""

    // ---------------- 替换净化 ----------------

    suspend fun enabledReplaceRules(): List<ActiveReplaceRule> =
        db.replaceRuleDao().enabledOrdered().map {
            ActiveReplaceRule(it.pattern, it.replacement, it.scope, it.isRegex)
        }

    /** 章节内容加载管道的替换净化入口（先于 markdown strip / sanitizeHtml） */
    suspend fun applyReplace(content: String, sourceUrl: String, sourceName: String): String {
        if (content.isEmpty()) return content
        val rules = enabledReplaceRules()
        if (rules.isEmpty()) return content
        return ReplaceEngine.apply(content, rules, sourceUrl, sourceName)
    }

    companion object {
        /** v0.4.22：视频直链甄别（章节 URL 形态）：mp4/ts/m3u8 扩展名、mime_type=video、视频 CDN 路径 */
        fun String.isVideoDirectLink(): Boolean {
            val u = this.substringBefore('?')
            return this.contains("mime_type=video") ||
                u.endsWith(".mp4") || u.endsWith(".ts") || u.endsWith(".m3u8") ||
                u.contains("/video/tos/")
        }
    }
}
