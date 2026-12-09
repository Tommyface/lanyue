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

            ReaderContentBody(
                vm = vm,
                nav = nav,
                theme = theme,
                bodyStyle = bodyStyle,
                displayContent = displayContent,
                isComic = isComic,
                isVertical = isVertical,
                pageMode = pageMode,
                page = page,
                pagesSize = pages.size,
                widthPx = widthPx,
                flipDir = flipDir,
                flipProgress = flipProgress,
                verticalScrollState = verticalScrollState,
                pageTextAt = { pageTextAt(it) },
                onSwipeChapterByDrag = { swipeChapterByDrag(it) }
            )

            ReaderTtsLayer(context = context, isComic = isComic, ttsMsg = ttsMsg)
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

            if (jumpOpen) {
                ReaderJumpDialog(
                    chapterCount = vm.chapters.size,
                    pageCount = if (isVertical || isComic) 1 else pages.size,
                    onJumpChapter = { vm.loadChapter(it) },
                    onJumpPage = { page = it },
                    onClose = { jumpOpen = false }
                )
            }
            }
        }
    }
}
