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
import androidx.compose.foundation.layout.BoxScope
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


/**
 * 第五批：章节列表抽屉——标题 + 已缓存标记 + 当前章高亮，点击跳章并保留阅读进度。
 */
@Composable
internal fun ChapterDrawer(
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
internal fun TtsControlBar(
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


@Composable
internal fun ReaderMenu(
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

/** T-27：朗读控制条 + 朗读提示层（Box 内浮层，行为不变） */
@Composable
internal fun BoxScope.ReaderTtsLayer(
    context: Context,
    isComic: Boolean,
    ttsMsg: String?
) {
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
}

/** T-27：进度跳转对话框，跳转动作通过回调上抛，行为不变 */
@Composable
internal fun ReaderJumpDialog(
    chapterCount: Int,
    pageCount: Int,
    onJumpChapter: (Int) -> Unit,
    onJumpPage: (Int) -> Unit,
    onClose: () -> Unit
) {
// 第六批：进度跳转对话框——输入百分比（0-100）跳全书近似位置，可另选章节
    var jumpText by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { onClose() },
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
                    onJumpChapter(ReaderTuning.percentToChapterIndex(target, chapterCount))
                } else {
                    onJumpPage(ReaderTuning.percentToPageIndex(target, pageCount))
                }
                onClose()
            }) { Text("跳转") }
        },
        dismissButton = {
            TextButton(onClick = { onClose() }) { Text("取消") }
        }
    )
}
