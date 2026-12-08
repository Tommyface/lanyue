package io.lanread.app.ui

import android.Manifest
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextPaint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.PlatformTextStyle
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavController
import coil.compose.AsyncImage
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.BookEntity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import io.lanread.app.data.Prefs
import io.lanread.app.ReaderKeyHook
import io.lanread.app.reader.ChapterIndexScanner
import io.lanread.app.reader.ChapterProgress
import io.lanread.app.reader.FlipDecision
import io.lanread.app.reader.FlipDirection
import io.lanread.app.reader.FlipStateMachine
import io.lanread.app.reader.ReaderTuning
import io.lanread.app.reader.PageModes
import io.lanread.app.reader.Paginator
import io.lanread.app.reader.ReaderChapter
import io.lanread.app.tts.ReadAloudSession
import io.lanread.app.tts.TtsMode
import io.lanread.app.tts.TtsPhase
import io.lanread.app.reader.TxtCodec
import io.lanread.app.source.SourceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer

/** v0.4.65：章节内容内存缓存上限（章） */
private const val CHAPTER_CACHE_MAX = 12

class ReaderViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    val repo = SourceRepository(db, app)
    private val bookDao = db.bookDao()

    var content by mutableStateOf("")
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var book by mutableStateOf<BookEntity?>(null)
        private set

    /** v0.4.19 图片解密：imageDecode 规则存在时，图片 URL → 解密后本地 file:// 的映射 */
    var imageUrls by mutableStateOf<List<String>>(emptyList())
        private set

    /** v0.4.30：连续阅读——目录列表 + 当前章节索引 + 章节标题（第五批：本地/在线统一为 ReaderChapter） */
    var chapters by mutableStateOf<List<ReaderChapter>>(emptyList())
        private set
    var currentChapter by mutableStateOf(0)
        private set
    var currentChapterTitle by mutableStateOf("")
        private set

    /** 第五批：章节索引驱动——本地书整本解码缓存 + 章节索引 DAO */
    private val chapterDao = db.bookChapterDao()
    private var wholeText: String? = null

    /**
     * v0.4.52：章节内容缓存——预加载后续章节，避免翻页闪烁。
     * v0.4.65：改成 LRU（accessOrder + 上限）。旧版无上限，长时间连续阅读
     * 每章正文都留在内存里，几百章后可达数十 MB，低内存机被系统杀进程。
     */
    private val chapterCache = object : java.util.LinkedHashMap<Int, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?): Boolean =
            size > CHAPTER_CACHE_MAX
    }

    /** v0.4.65：切章令牌——每次 loadChapter 自增，异步结果回来时令牌不一致即丢弃 */
    private var loadToken = 0

    fun load(bookId: Long, chapter: Int, url: String) {
        ++loadToken
        viewModelScope.launch {
            loading = true
            error = null
            try {
                val b = bookDao.byId(bookId)
                book = b
                if (b == null) {
                    error = "书籍不存在（可能已被移除）"
                    loading = false
                    return@launch
                }
                // v0.4.51：从书架进入在线书时 URL 是书 URI——始终加载目录拿章节 URL
                val savedChapter = b.chapterIndex.takeIf { it > 0 } ?: 0
                currentChapter = savedChapter
                val loadUrl = if (b.type != 0 && url == b.uri) {
                    // 从书架进入：加载目录拿章节 URL
                    loadTocAndGetUrl(b, savedChapter)
                } else url
                if (b.type == 0) {
                    // 第五批：本地书章节索引驱动——惰性建索引 + 按章加载
                    chapters = ensureLocalIndex(b)
                    if (currentChapter < 0 || currentChapter >= chapters.size) currentChapter = 0
                    content = localChapterText(chapters[currentChapter])
                    currentChapterTitle = chapters.getOrNull(currentChapter)?.title ?: ""
                } else {
                    content = repo.content(b.sourceId, loadUrl)
                }
                // v0.4.56：替换净化管道——规则替换先于 sanitizeHtml（UI 层 markdown strip）
                if (b.type != 0) {
                    content = repo.applyReplace(content, repo.sourceUrlOf(b.sourceId), b.sourceName)
                }
                if (content.isBlank()) error = "正文为空：书源规则未能提取内容"
                // v0.4.19：漫画图片解密管线（imageDecode 规则）
                if (b.type == 2 && content.contains("<img")) {
                    imageUrls = withContext(Dispatchers.IO) {
                        repo.decryptImages(b.sourceId, content)
                    }
                }
                // v0.4.30：异步加载目录用于连续阅读
                if (b.type != 0) loadTocAsync(b)
                // v0.4.52：当前章节入缓存 + 预加载后续章节
                if (b.type != 0 && currentChapter > 0) {
                    synchronized(chapterCache) { chapterCache[currentChapter] = content }
                    preloadChapters()
                }
            } catch (e: Exception) {
                error = "加载失败：${e.message}"
            }
            loading = false
        }
    }

    /** v0.4.30：异步加载目录（不阻塞正文显示） */
    private fun loadTocAsync(b: BookEntity) {
        viewModelScope.launch {
            try {
                val info = repo.bookInfo(b.sourceId, b.uri)
                val tocUrl = info?.tocUrl ?: b.uri
                chapters = repo.toc(b.sourceId, tocUrl).map { ReaderChapter(it.index, it.title, it.url) }
                currentChapterTitle = chapters.getOrNull(currentChapter)?.title ?: ""
            } catch (_: Exception) {}
        }
    }

    /** v0.4.50：同步加载目录并返回指定章节的 URL（用于从书架恢复进度） */
    private suspend fun loadTocAndGetUrl(b: BookEntity, chapterIdx: Int): String {
        return try {
            val info = repo.bookInfo(b.sourceId, b.uri)
            val tocUrl = info?.tocUrl ?: b.uri
            chapters = repo.toc(b.sourceId, tocUrl).map { ReaderChapter(it.index, it.title, it.url) }
            currentChapterTitle = chapters.getOrNull(chapterIdx)?.title ?: ""
            return chapters.getOrNull(chapterIdx)?.url ?: b.uri
        } catch (_: Exception) {
            b.uri
        }
    }

    /** 第五批：本地书章节索引——已有索引直接用，否则整本扫描惰性建立（无标题则单章兜底） */
    private suspend fun ensureLocalIndex(b: BookEntity): List<ReaderChapter> {
        // v0.4.65：建索引（DAO + 整本扫描 + 插入几百行）全部放到 IO，
        // 旧实现在 Main 线程同步跑，打开大 TXT 时 ANR。
        var rows = withContext(Dispatchers.IO) { chapterDao.byBook(b.id) }
        if (rows.isEmpty()) {
            val text = loadWholeText(b)
            val entries = withContext(Dispatchers.Default) { ChapterIndexScanner.scan(text) }
            rows = entries.map {
                io.lanread.app.data.BookChapterEntity(b.id, it.idx, it.title, it.start, it.end)
            }
            withContext(Dispatchers.IO) { chapterDao.insertAll(rows) }
            // 旧书进度兼容：progressPos 是旧统一分页换算出的全局字符位置
            val idx = if (b.progressPos >= 0) ChapterProgress.locate(entries, b.progressPos) else 0
            if (idx > 0) {
                currentChapter = idx
                bookDao.update(b.copy(chapterIndex = idx, page = 0))
            }
        }
        return rows.map { ReaderChapter(it.idx, it.title, "", it.startPos, it.endPos) }
    }

    private suspend fun loadWholeText(b: BookEntity): String {
        wholeText?.let { return it }
        val t = withContext(Dispatchers.IO) {
            runCatching {
                getApplication<android.app.Application>().contentResolver
                    .openInputStream(android.net.Uri.parse(b.uri))
                    ?.use { it.readBytes() }
                    ?.let { TxtCodec.decode(it) }
            }.getOrNull() ?: ""
        }
        wholeText = t
        return t
    }

    /** 按章取本地正文：优先独立章节文件，其次整本文本按偏移切片 */
    private suspend fun localChapterText(c: ReaderChapter): String {
        val bookId = book?.id ?: 0
        val file = withContext(Dispatchers.IO) {
            io.lanread.app.shelf.ChapterCacheStore.read(getApplication(), bookId, c.index)
        }
        if (!file.isNullOrBlank()) return file
        if (c.start >= 0) {
            val wt = loadWholeText(book ?: return "")
            return wt.substring(c.start, c.end.coerceAtMost(wt.length))
        }
        return loadWholeText(book ?: return "")
    }

    /** v0.4.52：连续阅读——加载下一章（优先用缓存，无缓存才加载） */
    fun loadNextChapter() = loadChapter(currentChapter + 1)

    /**
     * v0.4.64：连续阅读——加载上一章。标记落到章末（左右模式末页 / 上下模式底部），
     * 由阅读页在内容就绪后消费该标记。
     */
    var landingAtChapterEnd by mutableStateOf(false)
        private set

    // v0.4.64：切章瞬间的正文快照——只有正文真正换成目标章节后才允许落到章末，
    // 否则本地书异步加载时会拿上一章末页位置去顶替新章落点。
    private var landingAnchor: String = ""

    fun landingReady(): Boolean =
        landingAtChapterEnd && !loading && content.isNotBlank() && content != landingAnchor

    fun consumeLandingAtEnd(): Boolean {
        if (!landingAtChapterEnd) return false
        landingAtChapterEnd = false
        return true
    }

    fun loadPrevChapter() {
        if (currentChapter <= 0 || chapters.isEmpty()) return
        landingAnchor = content
        landingAtChapterEnd = true
        expectingLanding = true
        loadChapter(currentChapter - 1)
    }

    /** v0.4.65：标记"下一次切章是回翻，需要落到章末" */
    private var expectingLanding = false

    /** 第五批：索引驱动的任意跳章（本地/在线统一入口，章节列表抽屉共用） */
    fun loadChapter(idx: Int) {
        val nextIdx = idx
        if (nextIdx < 0 || nextIdx >= chapters.size) return
        val next = chapters[nextIdx]
        // v0.4.65：切章竞态——旧实现先提交 currentChapter 再起协程，且多个异步分支
        // 无条件写 content/title；快速连续翻章时，先发出的请求后返回会把正文覆盖回上一章。
        // 这里用自增令牌：只有最后一次切章的结果允许落屏。
        val token = ++loadToken
        val wantLanding = expectingLanding
        expectingLanding = false
        if (!wantLanding) {
            // 普通切章：清掉上一轮的"落章末"标记，避免失败/取消后残留，下一章莫名跳末页
            landingAtChapterEnd = false
            landingAnchor = ""
        }
        currentChapter = nextIdx
        error = null
        if (book?.type == 0) {
            viewModelScope.launch {
                loading = true
                try {
                    val text = localChapterText(next)
                    if (token != loadToken) return@launch
                    content = text
                    currentChapterTitle = next.title
                    if (content.isBlank()) error = "正文为空：章节内容缺失"
                } catch (e: Exception) {
                    if (token == loadToken) error = "加载失败：${e.message}"
                }
                if (token == loadToken) loading = false
                if (token == loadToken && !wantLanding) landingAtChapterEnd = false
            }
            return
        }
        // v0.4.52：优先用缓存——有则直接用（不闪烁），无则显示加载态
        val cached = synchronized(chapterCache) { chapterCache[nextIdx] }
        if (cached != null) {
            content = cached
            currentChapterTitle = next.title
            loading = false
            if (book?.type == 2 && content.contains("<img")) {
                viewModelScope.launch {
                    imageUrls = withContext(Dispatchers.IO) {
                        repo.decryptImages(book?.sourceId ?: 0, content)
                    }
                }
            }
            return
        }
        viewModelScope.launch {
            loading = true
            try {
                // 第四批：内存未命中先查持久缓存（预取/批量缓存落盘）
                val disk = withContext(Dispatchers.IO) {
                    io.lanread.app.shelf.ChapterCacheStore.read(getApplication(), book?.id ?: 0, nextIdx)
                }
                if (token != loadToken) return@launch
                if (!disk.isNullOrBlank()) {
                    content = disk
                    currentChapterTitle = next.title
                    synchronized(chapterCache) { chapterCache[nextIdx] = disk }
                    return@launch
                }
                val raw = repo.content(book?.sourceId ?: 0, next.url)
                val replaced = repo.applyReplace(raw, repo.sourceUrlOf(book?.sourceId ?: 0), book?.sourceName ?: "")
                // v0.4.65：网络返回时若已切到别的章，丢弃本次结果
                if (token != loadToken) return@launch
                content = replaced
                currentChapterTitle = next.title
                if (content.isBlank()) error = "正文为空：书源规则未能提取内容"
                if (book?.type == 2 && content.contains("<img")) {
                    imageUrls = withContext(Dispatchers.IO) {
                        repo.decryptImages(book?.sourceId ?: 0, replaced)
                    }
                }
                synchronized(chapterCache) { chapterCache[nextIdx] = replaced }
                preloadChapters()
            } catch (e: Exception) {
                if (token == loadToken) error = "加载失败：${e.message}"
            }
            if (token == loadToken) loading = false
        }
    }

    /** v0.4.52：预加载后续 N 章内容到缓存（第四批：N 可设置 + 落盘持久缓存） */
    private fun preloadChapters() {
        if (chapters.isEmpty() || book?.type == 0) return
        viewModelScope.launch {
            val sourceId = book?.sourceId ?: return@launch
            val bookId = book?.id ?: return@launch
            val ahead = io.lanread.app.data.SyncPrefs.autoCacheAhead(getApplication())
            // v0.4.65：先取章节列表与当前章快照——旧实现循环里反复读可变状态，
            // 预取途中用户切章/刷新目录会导致越界或把错章内容写进缓存键
            val tocSnapshot = chapters
            val startIdx = currentChapter + 1
            val endIdx = (startIdx + ahead).coerceAtMost(tocSnapshot.size - 1)
            for (i in startIdx..endIdx) {
                if (synchronized(chapterCache) { chapterCache.containsKey(i) }) continue
                val url = tocSnapshot.getOrNull(i)?.url ?: continue
                runCatching {
                    val raw = repo.content(sourceId, url)
                    if (raw.isNotBlank()) {
                        val replaced = repo.applyReplace(raw, repo.sourceUrlOf(sourceId), book?.sourceName ?: "")
                        synchronized(chapterCache) {
                            chapterCache[i] = replaced
                        }
                        withContext(Dispatchers.IO) {
                            io.lanread.app.shelf.ChapterCacheStore.write(getApplication(), bookId, i, replaced)
                        }
                    }
                }
            }
        }
    }

    fun saveProgress(bookId: Long, chapter: Int, page: Int, charPos: Int = -1) {
        viewModelScope.launch {
            val b = bookDao.byId(bookId) ?: return@launch
            // v0.4.65：只更新进度四字段，避免整行覆盖别处（书架改名/换组/换封面）的并发修改
            bookDao.updateProgress(
                id = bookId,
                chapterIndex = chapter,
                page = page,
                lastReadAt = System.currentTimeMillis(),
                progressPos = if (b.type == 0 && charPos >= 0) charPos else b.progressPos
            )
            // 第四批：读完一章（翻页即保存进度）触发预取下一批
            if (b.type != 0) preloadChapters()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    nav: NavController,
    bookId: Long,
    chapterArg: Int,
    urlArg: String
) {
    val context = LocalContext.current
    val app = context.applicationContext as android.app.Application
    val vm: ReaderViewModel = viewModel(factory = viewModelFactory {
        initializer { ReaderViewModel(app) }
    })
    LaunchedEffect(bookId, chapterArg, urlArg) { vm.load(bookId, chapterArg, urlArg) }

    var fontSize by remember { mutableStateOf(ReaderTuning.clampFontSize(Prefs.fontSize(context))) }
    var themeIndex by remember { mutableStateOf(Prefs.readerTheme(context)) }
    var pageMode by remember { mutableStateOf(PageModes.sanitize(Prefs.pageMode(context))) }
    // 第六批：排版调节（字号/行距/字间距）+ 音量键翻页 + 屏幕常亮 + 跳转
    var lineSpacing by remember { mutableStateOf(ReaderTuning.clampLineSpacing(Prefs.lineSpacing(context))) }
    var letterSpacingEm by remember { mutableStateOf(ReaderTuning.clampLetterSpacing(Prefs.letterSpacingEm(context))) }
    var volumeKeyOn by remember { mutableStateOf(Prefs.volumeKeyPage(context)) }
    var jumpOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf(0) }
    var restored by remember { mutableStateOf(false) }
    var reachedEnd by remember { mutableStateOf(false) }  // v0.4.30：到达末页标志（连续阅读用）
    var verticalScrollState by remember { mutableStateOf(androidx.compose.foundation.ScrollState(0)) }  // v0.4.37：上下滚动连续阅读
    var ttsMsg by remember { mutableStateOf<String?>(null) }
    // v0.4.56：翻页动画状态（拖拽/程序化触发共用）
    var flipDir by remember { mutableStateOf<FlipDirection?>(null) }
    var flipProgress by remember { mutableStateOf(0f) }
    var flipping by remember { mutableStateOf(false) }
    val fsm = remember { FlipStateMachine() }
    val flipScope = rememberCoroutineScope()
    var flipTo by remember { mutableStateOf<(Int) -> Unit>({}) }
    // v0.4.64：跨章翻页守卫——章边界触发后需离开边界才重新武装，避免自动连翻
    var autoChapterSuppressedUntil by remember { mutableStateOf(0L) }
    var topBoundaryArmed by remember { mutableStateOf(false) }
    var bottomBoundaryArmed by remember { mutableStateOf(false) }
    // v0.4.64：必须"滚动离开过顶部"才允许回翻上一章，避免刚进章节（停在顶部）被误判
    var scrolledFromTop by remember { mutableStateOf(false) }
    val isComic = vm.book?.type == 2
    val isVertical = !isComic && pageMode == PageModes.SCROLL  // 上下滚动模式
    val animateFlip = !isComic && PageModes.hasFlipAnimation(pageMode)

    val theme = ReaderThemes[themeIndex.coerceIn(0, ReaderThemes.size - 1)]

    // 第五批：章节列表抽屉状态 + 已缓存章节标记
    var chapterDrawerOpen by remember { mutableStateOf(false) }
    var cachedChapters by remember { mutableStateOf(setOf<Int>()) }
    LaunchedEffect(vm.currentChapter, vm.book?.id, vm.chapters.size) {
        val id = vm.book?.id ?: return@LaunchedEffect
        if (vm.book?.type != 0) {
            cachedChapters = withContext(Dispatchers.IO) {
                io.lanread.app.shelf.ChapterCacheStore.cachedIndexes(app, id)
            }
        }
    }

    // v0.4.58：朗读会话常驻 Application 作用域，退出阅读页时停止朗读
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    DisposableEffect(Unit) {
        onDispose { if (ReadAloudSession.isActive) ReadAloudSession.stop(context) }
    }

    // 第六批：屏幕常亮——阅读页前台自动 FLAG_KEEP_SCREEN_ON，离开清除
    val activityWindow = (context as? android.app.Activity)?.window
    DisposableEffect(Unit) {
        activityWindow?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activityWindow?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 第六批：音量键翻页——仅开关打开且阅读页前台时挂钩（音量下=下一页、音量上=上一页）
    DisposableEffect(volumeKeyOn, isComic) {
        if (volumeKeyOn && !isComic) {
            ReaderKeyHook.onNextPage = {
                if (isVertical) { /* 上下滚动模式不拦截翻页 */ }
                else if (reachedEnd) vm.loadNextChapter() else flipTo(page + 1)
            }
            ReaderKeyHook.onPrevPage = {
                if (!isVertical) {
                    if (page > 0) flipTo(page - 1) else if (vm.currentChapter > 0) vm.loadPrevChapter()
                }
            }
            ReaderKeyHook.active = true
        } else {
            ReaderKeyHook.deactivate()
        }
        onDispose { ReaderKeyHook.deactivate() }
    }

    Scaffold(
        containerColor = theme.bg,
        topBar = {
            if (menuOpen) {
                TopAppBar(
                    title = {
                        Text(
                            vm.book?.title ?: "正在阅读",
                            color = theme.text,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { nav.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = theme.text)
                        }
                    },
                    actions = {
                        IconButton(onClick = { menuOpen = false }) {
                            Icon(Icons.AutoMirrored.Filled.List, "收起菜单", tint = theme.dim)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = theme.bg)
                )
            }
        }
    ) { padding ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .background(theme.bg)
                .pointerInput(vm.content, isComic, pageMode) {
                    detectTapGestures(
                        onDoubleTap = {
                            // v0.4.29：双击正文弹出设置菜单
                            if (!isComic) menuOpen = !menuOpen
                        },
                        onTap = { offset ->
                            val w = size.width
                            when {
                                isComic -> menuOpen = !menuOpen
                                isVertical -> { /* 上下滚动模式：单击不翻页，滚动即阅读 */ }
                                offset.x < w / 3f -> {
                                    // v0.4.64：首页再往前 → 上一章（落到章末页）
                                    if (page > 0) {
                                        flipTo(page - 1)
                                    } else if (vm.currentChapter > 0) {
                                        vm.loadPrevChapter()
                                    }
                                }
                                offset.x > w * 2f / 3f -> {
                                    if (reachedEnd) {
                                        // v0.4.30：翻到末页再翻 → 自动加载下一章
                                        vm.loadNextChapter()
                                    } else {
                                        flipTo(page + 1)
                                    }
                                }
                            }
                        }
                    )
                }
        ) {
            val density = LocalDensity.current
            val textWidth = (maxWidth - 32.dp).coerceAtLeast(100.dp)
            val textHeight = (maxHeight - 16.dp).coerceAtLeast(100.dp)
            val widthPx = with(density) { textWidth.toPx() }.toInt()
            // v0.4.64：正文 Text 上下各有 8.dp 内边距，可排字高度必须扣掉这 16.dp，
            // 否则分页比实际可见区域高一行，末行会被裁掉（表现为"排不满/排不下"）。
            val heightPx = with(density) { (textHeight - 16.dp).toPx() }.toInt()
            // 第六批：自定义字体——prefs 记录的 ttf/otf 无效时回退系统默认
            val readerTypeface = remember { ReaderFont.loadTypeface(context) }
            val readerFontFamily = remember(readerTypeface) {
                if (readerTypeface != null) FontFamily(readerTypeface) else FontFamily.Default
            }
            // 第六批：正文排版（字号/行距/字间距/字体）统一样式
            // v0.4.64：显式关闭字体附加内边距，与分页 StaticLayout(includePad=false) 对齐
            val bodyStyle = TextStyle(
                fontFamily = readerFontFamily,
                fontSize = fontSize.sp,
                lineHeight = (fontSize * lineSpacing).sp,
                letterSpacing = (fontSize * letterSpacingEm).sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            )
            // v0.4.64：分页画笔必须与渲染样式同源——字号走 sp（含系统字体缩放）、
            // 字间距按 em 同步，否则分页宽度与实际断行不一致，页底会空出几行。
            val paint = remember(fontSize, fontSize.sp, density, letterSpacingEm, readerTypeface) {
                TextPaint().apply {
                    textSize = with(density) { fontSize.sp.toPx() }
                    typeface = readerTypeface ?: Typeface.DEFAULT
                    letterSpacing = letterSpacingEm
                    isAntiAlias = true
                }
            }
            // v0.4.28：正文净化——书源正文常带 <p>/<br> HTML 标签（截图实锤裸露显示）。
            // 非漫画源在分页前净化成纯文本+换行（漫画源保留 <img> HTML 走图片渲染）。
            val displayContent = if (isComic) vm.content else sanitizeHtml(vm.content)
            // v0.4.29：上下滚动模式不分页，直接全文字滚动；左右翻页模式保留 Paginator 分页
            // v0.4.55：取消 lineHeight 显式设置——让 Compose 用字体自然行高，
            // 与 Paginator 的 StaticLayout(setLineSpacing(0f, 1.0f)) 一致，消除行高不匹配导致的空白
            val pages = if (!isVertical && !isComic) {
                remember(displayContent, fontSize, widthPx, heightPx, lineSpacing, letterSpacingEm, paint) {
                    Paginator.paginate(displayContent, widthPx, heightPx, paint, lineSpacing)
                }
            } else emptyList()

            // v0.4.30：检测到达末页（连续阅读触发条件）
            LaunchedEffect(page, pages.size) {
                reachedEnd = !isVertical && !isComic && pages.isNotEmpty() && page >= pages.size - 1
            }

            // v0.4.64：短章（内容不足一屏、滚动量为 0）时没有滚动事件可监听，
            // 用拖拽位移兜底：上滑进下一章、下滑回上一章。
            fun swipeChapterByDrag(dy: Float) {
                if (vm.loading || ReadAloudSession.isActive) return
                if (android.os.SystemClock.uptimeMillis() < autoChapterSuppressedUntil) return
                if (dy <= -48f) {
                    if (vm.currentChapter + 1 < vm.chapters.size) {
                        autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 700
                        vm.loadNextChapter()
                    }
                } else if (dy >= 48f) {
                    if (vm.currentChapter > 0) {
                        autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 700
                        vm.loadPrevChapter()
                    }
                }
            }

            fun pageTextAt(i: Int): String {
                if (pages.isEmpty()) return ""
                val idx = i.coerceIn(0, pages.size - 1)
                // v0.4.28：分页基于 displayContent（净化后），取页必须同源，否则净化后长度错位
                // v0.4.64：去掉页首尾换行——否则页顶/页底会多出空白行，挤占正文行预算
                return displayContent.substring(pages[idx].start, pages[idx].end).trim('\n')
            }

            // 第五批：本地书全局字符位置（章内页起始偏移 + 章节起始偏移），用于进度换算
            fun localCharPos(): Int {
                if ((vm.book?.type ?: 1) != 0) return -1
                val ch = vm.chapters.getOrNull(vm.currentChapter) ?: return -1
                if (ch.start < 0) return -1
                val p = pages.getOrNull(page) ?: return ch.start
                return ch.start + p.start
            }

            // v0.4.56：翻页动画执行（flipTo 供点击区域/TTS 回调；拖拽提交走同一动画）
            fun animateFlipTo(target: Int) {
                if (target !in pages.indices) return
                flipping = true
                val dir = if (target > page) FlipDirection.FORWARD else FlipDirection.BACK
                flipDir = dir
                flipProgress = 0f
                flipScope.launch {
                    val anim = Animatable(0f)
                    anim.animateTo(1f, tween(if (animateFlip) 220 else 1)) {
                        flipProgress = anim.value
                    }
                    page = target
                    flipDir = null
                    flipProgress = 0f
                    flipping = false
                }
            }
            fun cancelFlip() {
                flipScope.launch {
                    val anim = Animatable(flipProgress)
                    anim.animateTo(0f, tween(160)) {
                        flipProgress = anim.value
                    }
                    flipDir = null
                    flipProgress = 0f
                    flipping = false
                }
            }
            flipTo = { target ->
                if (!flipping && target in pages.indices && target != page) {
                    if (!animateFlip) {
                        page = target
                    } else {
                        animateFlipTo(target)
                    }
                }
            }
            // v0.4.56：拖拽翻页手势（仅动画模式启用；方向由首帧位移锁定，越界方向忽略）
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(isComic, pageMode, pages.size, vm.currentChapter) {
                        if (isComic || !animateFlip) return@pointerInput
                        var dirLocked = false
                        var lastDelta = 0f
                        detectHorizontalDragGestures(
                            onDragStart = {
                                if (!flipping) {
                                    dirLocked = false
                                    lastDelta = 0f
                                    flipDir = null
                                    flipProgress = 0f
                                }
                            },
                            onHorizontalDrag = { change, amt ->
                                change.consume()
                                lastDelta = amt
                                if (flipping || vm.loading) return@detectHorizontalDragGestures
                                if (!dirLocked) {
                                    val dir = if (amt < 0) FlipDirection.FORWARD else FlipDirection.BACK
                                    // v0.4.64：章首回翻 / 章末前翻同样允许起手，提交时跨章
                                    val allowed = if (dir == FlipDirection.FORWARD) {
                                        page < pages.size - 1 || vm.currentChapter + 1 < vm.chapters.size
                                    } else {
                                        page > 0 || vm.currentChapter > 0
                                    }
                                    if (!allowed) return@detectHorizontalDragGestures
                                    dirLocked = true
                                    fsm.start(dir)
                                    flipDir = dir
                                    flipProgress = 0f
                                } else if (flipDir != null) {
                                    flipProgress = fsm.onDrag(amt, widthPx)
                                }
                            },
                            onDragEnd = {
                                if (dirLocked && flipDir != null && !flipping) {
                                    // detectHorizontalDragGestures 不吐速度——用末帧位移近似判定甩动提交
                                    val dec = fsm.onDragEnd(lastDelta * 60f)
                                    val dir = flipDir
                                    val target = if (dir == FlipDirection.FORWARD) page + 1 else page - 1
                                    if (dec == FlipDecision.COMMIT && target in pages.indices) {
                                        animateFlipTo(target)
                                    } else if (dec == FlipDecision.COMMIT && dir == FlipDirection.FORWARD &&
                                        vm.currentChapter + 1 < vm.chapters.size
                                    ) {
                                        // 章末再前翻 → 下一章
                                        flipDir = null
                                        flipProgress = 0f
                                        flipping = false
                                        vm.loadNextChapter()
                                    } else if (dec == FlipDecision.COMMIT && dir == FlipDirection.BACK &&
                                        vm.currentChapter > 0
                                    ) {
                                        // 章首再回翻 → 上一章（落在末页）
                                        flipDir = null
                                        flipProgress = 0f
                                        flipping = false
                                        vm.loadPrevChapter()
                                    } else {
                                        cancelFlip()
                                    }
                                }
                            },
                            onDragCancel = {
                                if (dirLocked && flipDir != null && !flipping) cancelFlip()
                            }
                        )
                    }
            ) {
             // v0.4.30：章节切换时重置到第一页 + 重置末页标志
            // v0.4.64：跨章落点由 landingAtChapterEnd 决定（上一章落章末），
            // 自动跨章改用滚动位置监听（见下方 snapshotFlow），不再轮询。
            LaunchedEffect(vm.currentChapter) {
                reachedEnd = false
                topBoundaryArmed = false
                bottomBoundaryArmed = false
                scrolledFromTop = false
                // 章节刚切换的 700ms 内不响应边界，避免旧滚动位置残留导致连环跨章
                autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 700
                if (!vm.landingAtChapterEnd) {
                    page = 0
                    verticalScrollState.scrollTo(0)
                }
            }
            // v0.4.64：上一章内容就绪后落到章末（左右翻页=末页，上下滚动=底部）
            LaunchedEffect(vm.currentChapter, vm.content, pages.size, isVertical, vm.loading) {
                if (!vm.landingReady()) return@LaunchedEffect
                if (!isVertical && pages.isEmpty()) return@LaunchedEffect
                if (!vm.consumeLandingAtEnd()) return@LaunchedEffect
                restored = true
                autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 1200
                if (isVertical) {
                    // 等新章节完成测量再滚到底部，最多等 8 帧
                    var guard = 0
                    while (guard < 8 && verticalScrollState.maxValue <= 0) {
                        withFrameNanos { }
                        guard++
                    }
                    verticalScrollState.scrollTo(verticalScrollState.maxValue)
                    bottomBoundaryArmed = true
                    topBoundaryArmed = false
                    scrolledFromTop = true
                } else if (pages.isNotEmpty()) {
                    page = pages.size - 1
                }
            }
            // v0.4.64：上下滚动跨章——滚到底自动下一章，滚到顶自动上一章（带回弹守卫，防连翻）
            LaunchedEffect(isVertical, vm.currentChapter, vm.chapters.size, vm.content) {
                if (!isVertical) return@LaunchedEffect
                snapshotFlow { verticalScrollState.value to verticalScrollState.maxValue }
                    .distinctUntilChanged()
                    .collect { (value, max) ->
                        if (max <= 0) return@collect
                        if (vm.loading || ReadAloudSession.isActive) return@collect
                        if (android.os.SystemClock.uptimeMillis() < autoChapterSuppressedUntil) return@collect
                        val atBottom = value >= max - 12
                        val atTop = value <= 8
                        if (value > 80) scrolledFromTop = true
                        if (!atBottom && value < max - 80) bottomBoundaryArmed = false
                        if (!atTop && value > 80) topBoundaryArmed = false
                        if (atBottom && !bottomBoundaryArmed && vm.currentChapter + 1 < vm.chapters.size) {
                            bottomBoundaryArmed = true
                            autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 700
                            vm.loadNextChapter()
                        } else if (atTop && scrolledFromTop && !topBoundaryArmed && vm.currentChapter > 0) {
                            topBoundaryArmed = true
                            autoChapterSuppressedUntil = android.os.SystemClock.uptimeMillis() + 700
                            vm.loadPrevChapter()
                        }
                    }
            }
            // 首次加载恢复页级进度（漫画无页级进度）
            // v0.4.64：只在首次进入本书时恢复一次；换章不再套用旧章节页码
            LaunchedEffect(vm.content, pages.size) {
                if (restored || vm.landingAtChapterEnd) return@LaunchedEffect
                if (vm.content.isBlank()) return@LaunchedEffect
                if (!isVertical && pages.isEmpty()) return@LaunchedEffect
                restored = true
                val b = vm.book
                if (b != null && b.page > 0 && b.type != 2) {
                    page = b.page.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
                }
                // v0.4.51：内容加载完成即保存进度（修复退出时进度不同步）
                vm.saveProgress(bookId, vm.currentChapter, page, localCharPos())
            }
            // 翻页时持久化进度（左右翻页模式）
            LaunchedEffect(page) {
                if (restored && vm.content.isNotBlank()) {
                    vm.saveProgress(bookId, vm.currentChapter, page, localCharPos())
                }
            }
            // 上下滚动模式——章节切换时持久化进度
            LaunchedEffect(vm.currentChapter) {
                if (restored && vm.content.isNotBlank()) {
                    vm.saveProgress(bookId, vm.currentChapter, 0, localCharPos())
                }
            }

            // v0.4.58：TTS 朗读——自动翻页与手势翻页共用同一状态机路径：
            // 状态机 FlipNext -> flipTo -> 页面落位 LaunchedEffect -> onPageShown 朗读新页，
            // 朗读中手势翻页同样落到新页续读，互不冲突；上下滚动模式整章一条流。
            fun startTts(mode: TtsMode) {
                ttsMsg = null
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                val total = if (isVertical) 1 else pages.size
                val textProvider: (Int) -> String =
                    if (isVertical) { { displayContent } } else { { pageTextAt(it) } }
                ReadAloudSession.start(
                    context, page, total, mode,
                    textAt = textProvider,
                    onFlipTo = { flipTo(it) },
                    onChapterEnd = {
                        if (vm.currentChapter + 1 < vm.chapters.size) vm.loadNextChapter()
                        else ReadAloudSession.stop(context)
                    }
                )
            }
            LaunchedEffect(page) {
                if (ReadAloudSession.isActive && !isVertical && !isComic) {
                    ReadAloudSession.onPageShown(page)
                }
            }
            LaunchedEffect(pages.size, isVertical, isComic) {
                ReadAloudSession.onPageCountChanged(if (isVertical || isComic) 1 else pages.size)
            }
            // 连读模式跨章：新章节内容就绪后从第 0 页续读
            LaunchedEffect(vm.content) {
                if (ReadAloudSession.awaitingChapter && !isVertical) {
                    ReadAloudSession.onChapterContentLoaded(pages.size)
                }
            }
            ReadAloudSession.error?.let { err ->
                LaunchedEffect(err) {
                    ttsMsg = when (err) {
                        "TTS_ENGINE_FAILED" -> "系统 TTS 引擎初始化失败，请在设置中更换语音引擎"
                        else -> "朗读不可用：$err"
                    }
                    ReadAloudSession.error = null
                }
            }

            if (vm.loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (vm.error != null) {
                Column(
                    Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(vm.error ?: "", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { nav.popBackStack() }) { Text("返回") }
                }
            } else if (isComic) {
                // 漫画模式：纵向连续滚动图片（条漫）；视频条目占位卡可点击进播放页
                // v0.4.19：优先用解密管线产物（imageDecode 源），无则现场解析 <img>
                val imgs = if (vm.imageUrls.isNotEmpty()) vm.imageUrls else parseImgUrls(vm.content)
                ComicView(
                    images = imgs,
                    modifier = Modifier.fillMaxSize(),
                    onVideo = { url -> nav.navigate(Routes.video(url, vm.book?.title ?: "")) }
                )
            } else if (isVertical) {
                // v0.4.37：上下滚动模式——全文字连续滚动，滚到底部自动加载下一章
                Text(
                    displayContent,
                    color = theme.text,
                    style = bodyStyle,
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .pointerInput(vm.currentChapter, vm.content) {
                            // 仅当章节内容不足一屏（无可滚动空间）时接管上下滑动，避免与滚动冲突
                            var dragAcc = 0f
                            detectVerticalDragGestures(
                                onDragStart = { dragAcc = 0f },
                                onDragCancel = { dragAcc = 0f },
                                onDragEnd = {
                                    if (verticalScrollState.maxValue <= 0) swipeChapterByDrag(dragAcc)
                                    dragAcc = 0f
                                }
                            ) { change, dragAmount ->
                                if (verticalScrollState.maxValue <= 0) {
                                    change.consume()
                                    dragAcc += dragAmount
                                }
                            }
                        }
                        .verticalScroll(verticalScrollState)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
                // v0.4.64：滚动位置监听已合并到章节切换 LaunchedEffect（见上）
            } else {
                // v0.4.56：水平翻页模式——支持拖拽翻页动画（覆盖/仿真/无动画）
                val flipActive = flipDir != null && flipProgress > 0.001f
                Box(Modifier.fillMaxSize()) {
                    if (!flipActive) {
                        Text(
                            pageTextAt(page),
                            color = theme.text,
                            style = bodyStyle,
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    } else if (flipDir == FlipDirection.FORWARD) {
                        // 目标页在下层（覆盖模式随动滑入；仿真模式静止被覆页遮盖）
                        Text(
                            pageTextAt(page + 1),
                            color = theme.text,
                            style = bodyStyle,
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .graphicsLayer {
                                    translationX = if (!PageModes.hasCurlShading(pageMode)) (1f - flipProgress) * widthPx else 0f
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        // 当前页在上层滑出左侧
                        Box(
                            Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .graphicsLayer { translationX = -flipProgress * widthPx }
                        ) {
                            Text(
                                pageTextAt(page),
                                color = theme.text,
                                // v0.4.64：滑出页必须与静止页同一样式，否则字号行高不一致会抖动/溢行
                                style = bodyStyle,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clipToBounds()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                            if (PageModes.hasCurlShading(pageMode)) CurlShading()
                        }
                    } else {
                        // BACK：当前页在下层，上一页自左滑入覆于上层
                        Text(
                            pageTextAt(page),
                            color = theme.text,
                            style = bodyStyle,
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        Box(
                            Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .graphicsLayer { translationX = (flipProgress - 1f) * widthPx }
                        ) {
                            Text(
                                pageTextAt(page - 1),
                                color = theme.text,
                                style = bodyStyle,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clipToBounds()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                            if (PageModes.hasCurlShading(pageMode)) CurlShading()
                        }
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp)
                    ) {
                        if (vm.currentChapterTitle.isNotBlank()) {
                            Text(
                                vm.currentChapterTitle,
                                color = theme.dim,
                                fontSize = 10.sp,
                                fontFamily = LanType.Folio,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(2.dp))
                        }
                        Text(
                            "${page.coerceIn(0, (pages.size - 1).coerceAtLeast(0)) + 1} / ${pages.size}",
                            color = theme.dim,
                            fontSize = 11.sp,
                            fontFamily = LanType.Folio
                        )
                    }
                }
            }

            // v0.4.58：朗读控制条（播放/暂停/上一页/下一页/进度/语速）
            if (ReadAloudSession.isActive && !isComic) {
                TtsControlBar(
                    phase = ReadAloudSession.phase,
                    page = ReadAloudSession.page,
                    total = ReadAloudSession.totalPages,
                    rate = ReadAloudSession.rate,
                    onToggle = { ReadAloudSession.toggle() },
                    onPrev = { ReadAloudSession.prev() },
                    onNext = { ReadAloudSession.next(context) },
                    onStop = { ReadAloudSession.stop(context) },
                    onRate = { ReadAloudSession.setRate(context, it) },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 44.dp)
                )
            }

            ttsMsg?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(8.dp)
                )
            }

            // 第五批：章节列表抽屉——标题 + 缓存标记 + 当前章高亮，点击跳章
            if (chapterDrawerOpen) {
                ChapterDrawer(
                    chapters = vm.chapters,
                    current = vm.currentChapter,
                    cachedIdx = if ((vm.book?.type ?: 1) == 0) {
                        vm.chapters.map { it.index }.toSet()
                    } else cachedChapters,
                    onSelect = { i ->
                        chapterDrawerOpen = false
                        vm.loadChapter(i)
                    },
                    onClose = { chapterDrawerOpen = false },
                    theme = theme
                )
            }

            if (menuOpen) {
                ReaderMenu(
                    fontSize = fontSize,
                    onFontSize = { v ->
                        fontSize = v
                        Prefs.setFontSize(context, v)
                    },
                    lineSpacing = lineSpacing,
                    onLineSpacing = { up ->
                        lineSpacing = ReaderTuning.lineSpacingStep(lineSpacing, up)
                        Prefs.setLineSpacing(context, lineSpacing)
                    },
                    letterSpacingEm = letterSpacingEm,
                    onLetterSpacing = { up ->
                        letterSpacingEm = ReaderTuning.letterSpacingStep(letterSpacingEm, up)
                        Prefs.setLetterSpacingEm(context, letterSpacingEm)
                    },
                    volumeKeyOn = volumeKeyOn,
                    onVolumeKey = {
                        volumeKeyOn = it
                        Prefs.setVolumeKeyPage(context, it)
                    },
                    onJump = {
                        menuOpen = false
                        jumpOpen = true
                    },
                    themeIndex = themeIndex,
                    onTheme = { i ->
                        themeIndex = i
                        Prefs.setReaderTheme(context, i)
                    },
                    pageMode = pageMode,
                    onPageMode = { v ->
                        pageMode = v
                        Prefs.setPageMode(context, v)
                    },
                    showTts = !isComic,
                    ttsActive = ReadAloudSession.isActive,
                    onStart = { startTts(it) },
                    onStop = { ReadAloudSession.stop(context) },
                    onClose = { menuOpen = false },
                    onSwitchSource = {
                        menuOpen = false
                        vm.book?.let { b -> nav.navigate(Routes.book(b.id)) }
                    },
                    showSwitch = (vm.book?.type ?: 0) != 0,
                    onChapters = {
                        menuOpen = false
                        chapterDrawerOpen = true
                    },
                    onPrevChapter = {
                        menuOpen = false
                        vm.loadPrevChapter()
                    },
                    onNextChapter = {
                        menuOpen = false
                        vm.loadNextChapter()
                    },
                    chapterCount = vm.chapters.size,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(12.dp)
                )
            }

            // 第六批：进度跳转对话框——输入百分比（0-100）跳全书近似位置，可另选章节
            if (jumpOpen) {
                var jumpText by remember { mutableStateOf("") }
                val chapterCount = vm.chapters.size
                val pageCount = if (isVertical || isComic) 1 else pages.size
                AlertDialog(
                    onDismissRequest = { jumpOpen = false },
                    title = { Text("进度跳转") },
                    text = {
                        Column {
                            Text(
                                "输入 0-100 的百分比" +
                                    (if (chapterCount > 1) "，按章节跳转" else "，按本章页面跳转"),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = jumpText,
                                onValueChange = { s -> jumpText = s.filter { it.isDigit() }.take(3) },
                                label = { Text("百分比 (%)") },
                                singleLine = true
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val p = jumpText.toIntOrNull() ?: return@TextButton
                            val target = p.coerceIn(0, 100)
                            if (chapterCount > 1) {
                                vm.loadChapter(ReaderTuning.percentToChapterIndex(target, chapterCount))
                            } else {
                                page = ReaderTuning.percentToPageIndex(target, pageCount)
                            }
                            jumpOpen = false
                        }) { Text("跳转") }
                    },
                    dismissButton = {
                        TextButton(onClick = { jumpOpen = false }) { Text("取消") }
                    }
                )
            }
            }
        }
    }
}

/**
 * 第五批：章节列表抽屉——标题 + 已缓存标记 + 当前章高亮，点击跳章并保留阅读进度。
 */
@Composable
private fun ChapterDrawer(
    chapters: List<ReaderChapter>,
    current: Int,
    cachedIdx: Set<Int>,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
    theme: ReaderTheme,
    modifier: Modifier = Modifier
) {
    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(onClick = onClose)
    ) {
        val listState = rememberLazyListState()
        LaunchedEffect(Unit) {
            if (current > 0) listState.scrollToItem(current.coerceAtMost((chapters.size - 1).coerceAtLeast(0)))
        }
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(0.62f)
                .clickable(enabled = false, onClick = {}),
            color = theme.bg,
            shape = MaterialTheme.shapes.large
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text("章节目录", color = theme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.List, "收起章节列表", tint = theme.dim)
                    }
                }
                if (chapters.isEmpty()) {
                    Text(
                        "暂无章节索引",
                        color = theme.dim,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 16.dp)
                    ) {
                        items(chapters.size) { i ->
                            val c = chapters[i]
                            val isCurrent = i == current
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (isCurrent) theme.text.copy(alpha = 0.12f) else Color.Transparent
                                    )
                                    .clickable { onSelect(i) }
                                    .padding(horizontal = 16.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    c.title.ifBlank { "第 ${i + 1} 节" },
                                    color = if (isCurrent) theme.text else theme.dim,
                                    fontSize = if (isCurrent) 14.sp else 13.sp,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (c.index in cachedIdx) {
                                    Text(
                                        "已缓存",
                                        color = theme.dim,
                                        fontSize = 10.sp,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * v0.4.58：朗读控制条——播放/暂停/上一页/下一页/进度/语速滑条。
 */
@Composable
private fun TtsControlBar(
    phase: TtsPhase,
    page: Int,
    total: Int,
    rate: Float,
    onToggle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onStop: () -> Unit,
    onRate: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 4.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPrev, enabled = page > 0) {
                    Icon(Icons.Filled.SkipPrevious, "上一页")
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onToggle) {
                    Icon(
                        if (phase == TtsPhase.PLAYING) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (phase == TtsPhase.PLAYING) "暂停" else "继续",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onNext, enabled = page < total - 1) {
                    Icon(Icons.Filled.SkipNext, "下一页")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${page + 1} / $total",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onStop) { Text("停止朗读") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("语速", fontSize = 12.sp)
                Slider(
                    value = rate,
                    onValueChange = onRate,
                    valueRange = 0.5f..3f,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(String.format("%.1f", rate), fontSize = 12.sp)
            }
        }
    }
}

/**
 * v0.4.28：正文 HTML 净化——书源正文常带 <p>/<br> 等标签（截图实锤裸露显示）。
 * 块级标签转换行、剥其余标签、解码常见 HTML 实体，输出纯文本供 Paginator 分页与 Text 渲染。
 * 参照 Legado ContentProcessor 的 replaceContent 净化语义（块级标签→\n）。
 */
private fun sanitizeHtml(html: String): String {
    if (html.isBlank()) return html
    var s = html
    // <br> 与块级闭合/开标签 → 换行
    s = s.replace(Regex("(?i)\\s*<\\s*br\\s*/?\\s*>"), "\n")
    s = s.replace(Regex("(?i)<\\s*/\\s*(p|div|section|article|li|h[1-6]|blockquote|tr|td|th)\\s*>"), "\n")
    s = s.replace(Regex("(?i)<\\s*(p|div|section|article|li|h[1-6]|blockquote|tr|td|th)\\b[^>]*>"), "\n")
    // 剥其余标签
    s = s.replace(Regex("<[^>]+>"), "")
    // 常见 HTML 实体解码
    s = s.replace("&nbsp;", " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&hellip;", "…").replace("&mdash;", "—").replace("&ndash;", "–")
        .replace("&ldquo;", "\u201C").replace("&rdquo;", "\u201D")
        .replace("&lsquo;", "\u2018").replace("&rsquo;", "\u2019")
    s = s.replace(Regex("&#(\\d+);")) { mr ->
        val code = mr.groupValues[1].toIntOrNull() ?: return@replace ""
        if (code in 0x20..0x10FFFF) code.toChar().toString() else ""
    }
    s = s.replace(Regex("&[a-zA-Z]+;"), "") // 未识别实体剥掉，避免残留 &xxx;
    // v0.4.54：剥离 markdown 标记（**粗体**、__粗体__、*斜体*、~~删除~~ 等）
    s = s.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
        .replace(Regex("__(.+?)__"), "$1")
        .replace(Regex("\\*(.+?)\\*"), "$1")
        .replace(Regex("~~(.+?)~~"), "$1")
        .replace(Regex("`(.+?)`"), "$1")
    // 压缩 3+ 连续空行为段间距
    s = s.replace(Regex("\n{3,}"), "\n\n")
    // v0.4.30：段落首行缩进（中文排版习惯）——每段首行加两个全角空格
    s = s.split("\n").joinToString("\n") { para ->
        if (para.isBlank()) para else "\u3000\u3000" + para.trimStart()
    }
    // v0.4.54：只 trim 首尾空白行，不 trim 首行缩进
    return s.trim { it == '\n' }
}

@Composable
private fun ReaderMenu(
    fontSize: Int,
    onFontSize: (Int) -> Unit,
    lineSpacing: Float,
    onLineSpacing: (Boolean) -> Unit,
    letterSpacingEm: Float,
    onLetterSpacing: (Boolean) -> Unit,
    volumeKeyOn: Boolean,
    onVolumeKey: (Boolean) -> Unit,
    onJump: () -> Unit = {},
    themeIndex: Int,
    onTheme: (Int) -> Unit,
    pageMode: Int,
    onPageMode: (Int) -> Unit,
    showTts: Boolean,
    ttsActive: Boolean,
    onStart: (TtsMode) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onSwitchSource: () -> Unit = {},
    showSwitch: Boolean = false,
    onChapters: () -> Unit = {},
    onPrevChapter: () -> Unit = {},
    onNextChapter: () -> Unit = {},
    chapterCount: Int = 0,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 2.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("阅读设置", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.AutoMirrored.Filled.List,
                        "收起",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("字号", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { onFontSize(ReaderTuning.fontSizeStep(fontSize, false)) }) {
                    Text("A－", fontSize = 14.sp)
                }
                Text("$fontSize", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { onFontSize(ReaderTuning.fontSizeStep(fontSize, true)) }) {
                    Text("A＋", fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            // 第六批：行距步进（1.0-2.0，step 0.1）
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("行距", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { onLineSpacing(false) }) {
                    Text("－", fontSize = 14.sp)
                }
                Text(String.format("%.1f", lineSpacing), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { onLineSpacing(true) }) {
                    Text("＋", fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            // 第六批：字间距步进（0-0.2em，step 0.02）
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("字间距", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { onLetterSpacing(false) }) {
                    Text("－", fontSize = 14.sp)
                }
                Text(String.format("%.2f", letterSpacingEm), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { onLetterSpacing(true) }) {
                    Text("＋", fontSize = 14.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            // 第六批：音量键翻页开关 + 跳转入口
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("音量键翻页", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                Switch(checked = volumeKeyOn, onCheckedChange = onVolumeKey)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("进度跳转", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = onJump) { Text("跳转") }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReaderThemes.forEachIndexed { i, t ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(32.dp)
                            .background(t.bg, MaterialTheme.shapes.small)
                            .clickable { onTheme(i) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            t.name,
                            fontSize = 12.sp,
                            color = if (i == themeIndex) t.text else t.dim
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("翻页方式", fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        PageModes.COVER to "覆盖翻页",
                        PageModes.SIMULATION to "仿真翻页",
                        PageModes.NONE to "无动画",
                        PageModes.SCROLL to "上下滚动"
                    ).forEach { (mode, label) ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (pageMode == mode) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.clickable { onPageMode(mode) }
                        ) {
                            Text(
                                label,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                color = if (pageMode == mode) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (chapterCount > 1) {
                // 第五批：章节目录入口（打开章节列表抽屉）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("章节目录", fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = onChapters) {
                        Text("共 $chapterCount 章")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (chapterCount > 1) {
                // v0.4.64：显式章节切换入口（章首/章末无需只靠手势跨章）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("章节切换", fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = onPrevChapter) { Text("上一章") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onNextChapter) { Text("下一章") }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (showSwitch) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("换源", fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = onSwitchSource) {
                        Text("搜索其它书源")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (showTts) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("听书", fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    if (ttsActive) {
                        OutlinedButton(onClick = onStop) { Text("停止朗读") }
                    } else {
                        listOf(
                            TtsMode.SINGLE_PAGE to "朗读本页",
                            TtsMode.TO_CHAPTER_END to "读到章末",
                            TtsMode.CONTINUOUS to "连读"
                        ).forEach { (m, label) ->
                            OutlinedButton(
                                onClick = { onStart(m) },
                                modifier = Modifier.padding(start = 6.dp)
                            ) { Text(label) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    !showTts -> "漫画：上下滚动阅读，双击弹出菜单"
                    pageMode == PageModes.SCROLL -> "上下滚动：滑动阅读，双击弹出设置"
                    else -> "水平翻页：左 1/3 上一页｜右 1/3 下一页｜可拖拽翻页｜双击弹出设置"
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 漫画阅读：解析 <img> 列表，Coil 纵向连续滚动（条漫式体验）
 *  v0.4.17：视频源章节（tiktokcdn mp4 等）混入时给出占位卡片而非报错崩溃
 *  v0.4.18：视频占位卡可点击进全屏 WebView 播放页 */
@Composable
private fun ComicView(
    images: List<String>,
    modifier: Modifier = Modifier,
    onVideo: (String) -> Unit = {}
) {
    val listState = rememberLazyListState()
    if (images.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    painterResource(io.lanread.app.R.drawable.ic_comic_placeholder),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "没有解析到图片（源规则未返回图片列表）",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        items(images.size) { i ->
            val url = images[i]
            if (url.isVideoLike()) {
                // 视频条目（如源把 tiktokcdn mp4 混进图片列表）：可点击的占位卡片
                // v0.4.23：自绘视频占位矢量（播放圆窗+水波进度）替代 emoji
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp)
                        .clickable { onVideo(url) },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            painterResource(io.lanread.app.R.drawable.ic_video_placeholder),
                            contentDescription = "视频章节",
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(44.dp)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "视频内容（第 ${i + 1} 项），点击播放",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                AsyncImage(
                    model = images[i],
                    contentDescription = "第${i + 1}张",
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/**
 * v0.4.56：仿真翻页的页曲阴影——Canvas 自绘渐变（交互参考 legado，实现自绘）。
 * 绘在移动页上层：前缘折叠暗带 + 自上而下宽度渐变的曲率阴影 + 轻高光。
 */
@Composable
private fun CurlShading() {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        // 主折叠带（右缘 8% 宽，左暗右透明——模拟页面上翘背光）
        val foldW = w * 0.08f
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.30f)),
                startX = w - foldW,
                endX = w
            ),
            topLeft = Offset(w - foldW, 0f),
            size = Size(foldW, h)
        )
        // 曲率软阴影（右缘 30% 宽，宽度随纵向高度变化由贝塞尔近似——用逐行渐变近似曲率）
        val softW = w * 0.30f
        val rows = 40
        for (i in 0 until rows) {
            val t = i.toFloat() / rows
            // 中部阴影最窄、上下最宽（页面曲率）
            val k = 0.75f + 0.5f * kotlin.math.abs(t - 0.5f)
            val bandW = softW * k.coerceAtMost(1.25f)
            val alpha = 0.10f * (1f - kotlin.math.abs(t - 0.5f) * 1.2f).coerceAtLeast(0.02f)
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = alpha)),
                    startX = w - bandW,
                    endX = w
                ),
                topLeft = Offset(w - bandW, h * t),
                size = Size(bandW, h / rows + 1f)
            )
        }
        // 折缝高光（紧贴主带左侧 2%）
        val hlW = w * 0.02f
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Color.White.copy(alpha = 0.18f)),
                startX = w - foldW - hlW,
                endX = w - foldW
            ),
            topLeft = Offset(w - foldW - hlW, 0f),
            size = Size(hlW, h)
        )
    }
}

/** 视频链接甄别：mp4/ts/m3u8/mime_type=video 或常见视频 CDN 路径特征 */
private fun String.isVideoLike(): Boolean {
    val u = this.substringBefore('?')
    return this.contains("mime_type=video") ||
        u.endsWith(".mp4") || u.endsWith(".ts") || u.endsWith(".m3u8") ||
        u.contains("/video/tos/")
}

private fun parseImgUrls(html: String): List<String> {
    val out = ArrayList<String>()
    for (m in Regex("""<img[^>]+src=["']([^"']+)["']""").findAll(html)) {
        out.add(m.groupValues[1])
    }
    // v0.4.22：视频直链章节标记（content() 产 <video-src>URL</video-src>）→ 占位卡播放
    for (m in Regex("""<video-src>([^<]+)</video-src>""").findAll(html)) {
        out.add(m.groupValues[1])
    }
    return out
}
