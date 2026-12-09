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
import androidx.compose.foundation.layout.BoxScope

/** T-27：阅读页正文渲染（加载中/错误/漫画/上下滚动/左右翻页），纯参数化提取，行为不变 */
@Composable
internal fun BoxScope.ReaderContentBody(
    vm: ReaderViewModel,
    nav: NavController,
    theme: ReaderTheme,
    bodyStyle: TextStyle,
    displayContent: String,
    isComic: Boolean,
    isVertical: Boolean,
    pageMode: String,
    page: Int,
    pagesSize: Int,
    widthPx: Int,
    flipDir: FlipDirection?,
    flipProgress: Float,
    verticalScrollState: androidx.compose.foundation.ScrollState,
    pageTextAt: (Int) -> String,
    onSwipeChapterByDrag: (Float) -> Unit
) {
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
                            if (verticalScrollState.maxValue <= 0) onSwipeChapterByDrag(dragAcc)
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
                    "${page.coerceIn(0, (pagesSize - 1).coerceAtLeast(0)) + 1} / ${pagesSize}",
                    color = theme.dim,
                    fontSize = 11.sp,
                    fontFamily = LanType.Folio
                )
            }
        }
    }
}
