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


/**
 * v0.4.28：正文 HTML 净化——书源正文常带 <p>/<br> 等标签（截图实锤裸露显示）。
 * 块级标签转换行、剥其余标签、解码常见 HTML 实体，输出纯文本供 Paginator 分页与 Text 渲染。
 * 参照 Legado ContentProcessor 的 replaceContent 净化语义（块级标签→\n）。
 */
internal fun sanitizeHtml(html: String): String {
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
