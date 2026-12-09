package io.lanread.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.lanread.app.tts.ReadAloudSession

// v0.4.58：TTS 朗读与翻页状态机的联动副作用（页面落位朗读、页数变化、跨章续读、错误提示）
@Composable
internal fun ReaderTtsEffects(
    page: Int,
    pageCount: Int,
    isVertical: Boolean,
    isComic: Boolean,
    content: String,
    onMessage: (String) -> Unit
) {
    LaunchedEffect(page) {
        if (ReadAloudSession.isActive && !isVertical && !isComic) {
            ReadAloudSession.onPageShown(page)
        }
    }
    LaunchedEffect(pageCount, isVertical, isComic) {
        ReadAloudSession.onPageCountChanged(if (isVertical || isComic) 1 else pageCount)
    }
    // 连读模式跨章：新章节内容就绪后从第 0 页续读
    LaunchedEffect(content) {
        if (ReadAloudSession.awaitingChapter && !isVertical) {
            ReadAloudSession.onChapterContentLoaded(pageCount)
        }
    }
    ReadAloudSession.error?.let { err ->
        LaunchedEffect(err) {
            onMessage(
                when (err) {
                    "TTS_ENGINE_FAILED" -> "系统 TTS 引擎初始化失败，请在设置中更换语音引擎"
                    else -> "朗读不可用：$err"
                }
            )
            ReadAloudSession.error = null
        }
    }
}
