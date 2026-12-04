package io.lanread.app

import android.view.KeyEvent

/**
 * 第六批：音量键翻页挂钩——阅读页前台且开关打开时置 active，
 * MainActivity.dispatchKeyEvent 据此拦截音量键转翻页（仅阅读页生效，离开即注销）。
 */
object ReaderKeyHook {
    @Volatile var active: Boolean = false
    var onNextPage: (() -> Unit)? = null
    var onPrevPage: (() -> Unit)? = null

    fun deactivate() {
        active = false
        onNextPage = null
        onPrevPage = null
    }

    /** 返回 true 表示音量键已被阅读页拦截消费 */
    fun dispatch(keyCode: Int): Boolean {
        if (!active) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> { onNextPage?.invoke(); true }
            KeyEvent.KEYCODE_VOLUME_UP -> { onPrevPage?.invoke(); true }
            else -> false
        }
    }
}
