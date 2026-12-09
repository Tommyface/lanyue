package io.lanread.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import io.lanread.app.reader.FlipDecision
import io.lanread.app.reader.FlipDirection
import io.lanread.app.reader.FlipStateMachine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// v0.4.56：翻页动画状态机（拖拽提交 / 点击 / TTS 共用同一动画路径）
internal class ReaderFlipAnimator(
    private val scope: CoroutineScope,
    private val page: () -> Int,
    private val setPage: (Int) -> Unit,
    private val pageCount: () -> Int,
    private val animate: () -> Boolean
) {
    var dir by mutableStateOf<FlipDirection?>(null)
        private set
    var progress by mutableStateOf(0f)
        private set
    var flipping by mutableStateOf(false)
        private set
    internal val fsm = FlipStateMachine()

    fun request(target: Int) {
        if (flipping || target !in 0 until pageCount() || target == page()) return
        if (!animate()) {
            setPage(target)
        } else {
            animateTo(target)
        }
    }

    fun animateTo(target: Int) {
        if (target !in 0 until pageCount()) return
        flipping = true
        dir = if (target > page()) FlipDirection.FORWARD else FlipDirection.BACK
        progress = 0f
        scope.launch {
            val anim = Animatable(0f)
            anim.animateTo(1f, tween(if (animate()) 220 else 1)) {
                progress = anim.value
            }
            setPage(target)
            dir = null
            progress = 0f
            flipping = false
        }
    }

    fun cancel() {
        scope.launch {
            val anim = Animatable(progress)
            anim.animateTo(0f, tween(160)) {
                progress = anim.value
            }
            dir = null
            progress = 0f
            flipping = false
        }
    }

    fun beginDrag(d: FlipDirection) {
        dir = d
        progress = 0f
    }

    fun updateDrag(p: Float) {
        progress = p
    }

    fun resetDrag() {
        dir = null
        progress = 0f
    }

    fun abortDrag() {
        dir = null
        progress = 0f
        flipping = false
    }
}

// v0.4.56：拖拽翻页手势（仅动画模式启用；方向由首帧位移锁定，越界方向忽略）
@Composable
internal fun ReaderFlipGestureArea(
    animator: ReaderFlipAnimator,
    isComic: Boolean,
    pageMode: Int,
    animateFlip: Boolean,
    pageCount: Int,
    page: Int,
    currentChapter: Int,
    chapterCount: Int,
    loading: Boolean,
    widthPx: Int,
    onNextChapter: () -> Unit,
    onPrevChapter: () -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(isComic, pageMode, pageCount, currentChapter) {
                if (isComic || !animateFlip) return@pointerInput
                var dirLocked = false
                var lastDelta = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        if (!animator.flipping) {
                            dirLocked = false
                            lastDelta = 0f
                            animator.resetDrag()
                        }
                    },
                    onHorizontalDrag = { change, amt ->
                        change.consume()
                        lastDelta = amt
                        if (animator.flipping || loading) return@detectHorizontalDragGestures
                        if (!dirLocked) {
                            val dir = if (amt < 0) FlipDirection.FORWARD else FlipDirection.BACK
                            // v0.4.64：章首回翻 / 章末前翻同样允许起手，提交时跨章
                            val allowed = if (dir == FlipDirection.FORWARD) {
                                page < pageCount - 1 || currentChapter + 1 < chapterCount
                            } else {
                                page > 0 || currentChapter > 0
                            }
                            if (!allowed) return@detectHorizontalDragGestures
                            dirLocked = true
                            animator.fsm.start(dir)
                            animator.beginDrag(dir)
                        } else if (animator.dir != null) {
                            animator.updateDrag(animator.fsm.onDrag(amt, widthPx))
                        }
                    },
                    onDragEnd = {
                        if (dirLocked && animator.dir != null && !animator.flipping) {
                            // detectHorizontalDragGestures 不吐速度——用末帧位移近似判定甩动提交
                            val dec = animator.fsm.onDragEnd(lastDelta * 60f)
                            val dir = animator.dir
                            val target = if (dir == FlipDirection.FORWARD) page + 1 else page - 1
                            if (dec == FlipDecision.COMMIT && target in 0 until pageCount) {
                                animator.animateTo(target)
                            } else if (dec == FlipDecision.COMMIT && dir == FlipDirection.FORWARD &&
                                currentChapter + 1 < chapterCount
                            ) {
                                // 章末再前翻 → 下一章
                                animator.abortDrag()
                                onNextChapter()
                            } else if (dec == FlipDecision.COMMIT && dir == FlipDirection.BACK &&
                                currentChapter > 0
                            ) {
                                // 章首再回翻 → 上一章（落在末页）
                                animator.abortDrag()
                                onPrevChapter()
                            } else {
                                animator.cancel()
                            }
                        }
                    },
                    onDragCancel = {
                        if (dirLocked && animator.dir != null && !animator.flipping) animator.cancel()
                    }
                )
            }
    ) {
        content()
    }
}
