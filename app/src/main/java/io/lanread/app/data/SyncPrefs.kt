package io.lanread.app.data

import android.content.Context

/**
 * Batch-4 additions: scheduled WebDAV backup and auto-cache settings.
 */
object SyncPrefs {
    private const val AUTO_BACKUP_ENABLED = "autoBackupEnabled"
    private const val AUTO_BACKUP_INTERVAL_HOURS = "autoBackupIntervalHours"
    private const val AUTO_CACHE_AHEAD = "autoCacheAhead"
    private const val SCHEDULED_BACKUP_HOURS = "scheduledBackupHours"

    // Allowed periodic backup intervals (hours).
    val BACKUP_INTERVAL_CHOICES = intArrayOf(6, 12, 24, 72)

    fun autoBackupEnabled(context: Context): Boolean =
        prefs(context).getBoolean(AUTO_BACKUP_ENABLED, false)

    fun setAutoBackupEnabled(context: Context, v: Boolean) {
        prefs(context).edit().putBoolean(AUTO_BACKUP_ENABLED, v).apply()
    }

    /** v0.4.65：记录"当前已排入 WorkManager 的周期小时数"，用于区分间隔是否真的变了 */
    fun scheduledBackupHours(context: Context): Int =
        prefs(context).getInt(SCHEDULED_BACKUP_HOURS, -1)

    fun setScheduledBackupHours(context: Context, v: Int) {
        prefs(context).edit().putInt(SCHEDULED_BACKUP_HOURS, v).apply()
    }

    fun autoBackupIntervalHours(context: Context): Int =
        prefs(context).getInt(AUTO_BACKUP_INTERVAL_HOURS, 24)

    fun setAutoBackupIntervalHours(context: Context, v: Int) {
        prefs(context).edit().putInt(AUTO_BACKUP_INTERVAL_HOURS, v).apply()
    }

    fun autoCacheAhead(context: Context): Int =
        prefs(context).getInt(AUTO_CACHE_AHEAD, io.lanread.app.shelf.DEFAULT_CACHE_AHEAD)

    fun setAutoCacheAhead(context: Context, v: Int) {
        prefs(context).edit()
            .putInt(AUTO_CACHE_AHEAD, io.lanread.app.shelf.clampCacheAhead(v)).apply()
    }

    private fun prefs(context: Context) =
        PrefsAccessor.get(context)
}

/** Internal bridge so SyncPrefs reuses the same SharedPreferences file as Prefs. */
private object PrefsAccessor {
    fun get(context: Context) =
        context.applicationContext.getSharedPreferences("lanread", Context.MODE_PRIVATE)
}
