package io.lanread.app.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.lanread.app.MainActivity

/**
 * 后台同步完成后的结果通知（L1-4）。
 *
 * ## 为什么后台同步必须发通知
 *
 * 定时同步跑在 WorkManager 里，用户看不到任何过程。改造前它只在失败时静默重试，
 * 成功了也没有任何痕迹 —— 于是「同步到底做了没有」只能靠进设置页反复点。
 * 有了结果通知，一次后台同步至少留下三样信息：推送/拉取/删除/冲突计数、
 * 完成时间、以及有冲突时的入口。
 *
 * ## 点击行为
 *
 * 通知点击进 `MainActivity`，并带上 `syncConflictId`。
 * 真实项目里更优雅的是 Navigation DeepLink，但那需要给 Manifest 加 intent-filter；
 * 这里用 extra + Activity 侧消费一次即可，零 Manifest 改动，行为等价。
 * 具体消费逻辑见说明文档的 `MainActivity/AppNav` 补丁段。
 *
 * ## 失败静默的边界
 *
 * 通知发不出去（系统关了通知权限、渠道被禁用）不影响同步结果本身：
 * 结果已经落在 [SyncConflictRecord] 里，设置页照样能看。
 */
object SyncNotifier {

    const val CHANNEL_ID = "sync_result"
    const val EXTRA_SYNC_ID = "syncConflictId"

    /** 固定 ID：每次同步覆盖上一条，避免定时任务攒出一串通知。 */
    private const val NOTIFICATION_ID = 0x5A17

    /**
     * 在 Application 启动时就把渠道建好。
     *
     * 为什么不在第一次 [notifyResult] 时懒创建：渠道要在系统「通知设置」里可见，
     * 用户才找得到「关掉同步通知」这个开关；如果只在后台同步成功那一刻才建，
     * 关掉通知权限的用户永远看不到这个渠道。
     * 建渠道本身幂等，重复调用只有一次实际效果。
     */
    fun ensureChannel(context: Context) {
        runCatching {
            val manager = context.applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "同步结果",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply {
                        description = "WebDAV 同步完成后的推送/拉取/冲突计数"
                    },
                )
            }
        }
        // 渠道建不出来（系统服务异常）不影响同步，通知发送时还会再兜一次
    }

    /** 成功同步的结果通知。有冲突时才在标题里点名，没冲突不制造存在感。 */
    fun notifyResult(context: Context, record: SyncConflictRecord) {
        val app = context.applicationContext
        val view = SyncResultPresenter.from(record)
        val title = if (record.conflictCount > 0) {
            "${view.headline} · ${record.conflictCount} 项冲突"
        } else {
            view.headline
        }
        post(app, title, view.detail, record.syncId)
    }

    /** 失败通知：只给原因，不显示四个计数（此时计数没有意义）。 */
    fun notifyFailure(context: Context, message: String, syncId: String) {
        val app = context.applicationContext
        val view = SyncResultPresenter.failure(message)
        post(app, view.headline, view.detail, syncId)
    }

    private fun post(context: Context, title: String, text: String, syncId: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // minSdk 26：渠道一定存在；这里再兜一次，防止进程被杀后渠道未建（理论上不会）
            ensureChannel(context)

            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_SYNC_ID, syncId)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pending = PendingIntent.getActivity(
                context,
                syncId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()

            manager.notify(NOTIFICATION_ID, notification)
        }
        // 通知失败不影响同步结论：记录已落盘，设置页仍可查看
    }
}
