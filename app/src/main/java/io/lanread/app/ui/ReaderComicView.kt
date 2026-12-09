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


/** 漫画阅读：解析 <img> 列表，Coil 纵向连续滚动（条漫式体验）
 *  v0.4.17：视频源章节（tiktokcdn mp4 等）混入时给出占位卡片而非报错崩溃
 *  v0.4.18：视频占位卡可点击进全屏 WebView 播放页 */
@Composable
internal fun ComicView(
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
internal fun CurlShading() {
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
internal fun String.isVideoLike(): Boolean {
    val u = this.substringBefore('?')
    return this.contains("mime_type=video") ||
        u.endsWith(".mp4") || u.endsWith(".ts") || u.endsWith(".m3u8") ||
        u.contains("/video/tos/")
}


internal fun parseImgUrls(html: String): List<String> {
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
