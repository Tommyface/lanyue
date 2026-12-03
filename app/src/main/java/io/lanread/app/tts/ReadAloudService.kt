package io.lanread.app.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.lanread.app.R

/**
 * Foreground service hosting the read-aloud notification controls. All playback
 * logic lives in [ReadAloudSession]; this service only shows/updates the
 * notification and forwards notification actions back to the session.
 */
class ReadAloudService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> ReadAloudSession.toggle()
            ACTION_NEXT -> ReadAloudSession.next(this)
            ACTION_PREV -> ReadAloudSession.prev()
            ACTION_STOP -> ReadAloudSession.stop(this)
            else -> Unit
        }
        startForeground(NOTIFY_ID, buildNotification())
        if (!ReadAloudSession.isActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.tts_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pauseLabel = if (ReadAloudSession.phase == TtsPhase.PLAYING) R.string.tts_pause else R.string.tts_play
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.tts_notify_title))
            .setContentText(getString(R.string.tts_notify_text))
            .setOngoing(ReadAloudSession.isActive)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(pauseLabel), pi(ACTION_TOGGLE))
            .addAction(0, getString(R.string.tts_prev), pi(ACTION_PREV))
            .addAction(0, getString(R.string.tts_next), pi(ACTION_NEXT))
            .addAction(0, getString(R.string.tts_stop), pi(ACTION_STOP))
            .build()
    }

    private fun pi(action: String): PendingIntent = PendingIntent.getService(
        this, action.hashCode(),
        Intent(this, ReadAloudService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    companion object {
        const val CHANNEL_ID = "read_aloud"
        const val NOTIFY_ID = 4001
        const val ACTION_TOGGLE = "io.lanread.tts.TOGGLE"
        const val ACTION_NEXT = "io.lanread.tts.NEXT"
        const val ACTION_PREV = "io.lanread.tts.PREV"
        const val ACTION_STOP = "io.lanread.tts.STOP"

        fun startForeground(context: Context) {
            val i = Intent(context, ReadAloudService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stopAll(context: Context) {
            context.stopService(Intent(context, ReadAloudService::class.java))
        }

        /** Notification content depends on session phase; refresh when it changes. */
        fun onSessionChanged() {
            // Service re-renders on each command; explicit refresh is unnecessary because
            // every session mutation is followed by a service action or stop. Kept as a
            // no-op hook so future sessions can push updates without API changes.
        }
    }
}
