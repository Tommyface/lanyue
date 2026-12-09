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
