package io.lanread.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.lanread.app.sync.SyncNotifier
import io.lanread.app.ui.AppNav
import io.lanread.app.ui.LanTheme

class MainActivity : ComponentActivity() {

    /**
     * 通知点击带进来的冲突 ID（L2-1）。
     *
     * 用一个 Compose 状态而不是在 setContent 里读一次 intent：应用已经在后台时点通知，
     * 走的不是 onCreate 而是 [onNewIntent]，只有状态变了 Compose 才会重新导航。
     * 冷启动时同样要先取值，所以从 [intent] 初始化。
     */
    private var pendingSyncId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // v0.4.23：状态栏沉浸——内容延伸到系统栏后面（图标颜色随主题自动深/浅）
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        pendingSyncId = intent?.getStringExtra(SyncNotifier.EXTRA_SYNC_ID)
        setContent {
            LanTheme {
                AppNav(conflictSyncId = pendingSyncId)
            }
        }
    }

    /** 应用已在后台时点同步通知，不会再走 onCreate，这里接住新的冲突 ID。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getStringExtra(SyncNotifier.EXTRA_SYNC_ID)
        if (!id.isNullOrBlank()) {
            // 先把旧值清空再赋值：两次点同一条通知也要能重新跳到冲突页
            pendingSyncId = null
            pendingSyncId = id
        }
    }

    // 第六批：音量键翻页——阅读页前台且开关打开时拦截音量键（音量下=下一页、音量上=上一页）
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            io.lanread.app.ReaderKeyHook.dispatch(event.keyCode)
        ) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
