package io.lanread.app.data

import android.content.Context

object Prefs {
    private const val NAME = "lanread"

    fun fontSize(context: Context): Int =
        prefs(context).getInt("fontSize", 18)

    fun setFontSize(context: Context, v: Int) {
        prefs(context).edit().putInt("fontSize", v).apply()
    }

    fun lineSpacing(context: Context): Float =
        prefs(context).getFloat("lineSpacing", 1.6f)

    fun setLineSpacing(context: Context, v: Float) {
        prefs(context).edit().putFloat("lineSpacing", v).apply()
    }

    // 第六批：正文字间距（em，0-0.2）
    fun letterSpacingEm(context: Context): Float =
        prefs(context).getFloat("letterSpacingEm", 0f)

    fun setLetterSpacingEm(context: Context, v: Float) {
        prefs(context).edit().putFloat("letterSpacingEm", v).apply()
    }

    // 第六批：自定义字体文件路径（空串 = 系统默认）
    fun readerFontPath(context: Context): String =
        prefs(context).getString("readerFontPath", "") ?: ""

    fun setReaderFontPath(context: Context, v: String) {
        prefs(context).edit().putString("readerFontPath", v).apply()
    }

    // 第六批：音量键翻页（默认关；音量下=下一页、音量上=上一页）
    fun volumeKeyPage(context: Context): Boolean =
        prefs(context).getBoolean("volumeKeyPage", false)

    fun setVolumeKeyPage(context: Context, v: Boolean) {
        prefs(context).edit().putBoolean("volumeKeyPage", v).apply()
    }

    fun readerTheme(context: Context): Int =
        prefs(context).getInt("readerTheme", 0)

    fun setReaderTheme(context: Context, v: Int) {
        prefs(context).edit().putInt("readerTheme", v).apply()
    }

    // 0=覆盖翻页 1=上下滚动 2=仿真翻页（页曲阴影） 3=无动画
    fun pageMode(context: Context): Int =
        prefs(context).getInt("pageMode", 0)

    fun setPageMode(context: Context, v: Int) {
        prefs(context).edit().putInt("pageMode", v).apply()
    }

    // 订阅源默认显示源 ID（0=未设置，自动选第一个）
    fun rssDefaultSourceId(context: Context): Long =
        prefs(context).getLong("rssDefaultSourceId", 0L)

    fun setRssDefaultSourceId(context: Context, v: Long) {
        prefs(context).edit().putLong("rssDefaultSourceId", v).apply()
    }

    // ---------- WebDAV（v0.4.65：密码改 Keystore AES-GCM 加密存储） ----------
    fun webdavUrl(context: Context): String =
        prefs(context).getString("webdavUrl", "") ?: ""

    fun setWebdavUrl(context: Context, v: String) {
        prefs(context).edit().putString("webdavUrl", v).apply()
    }

    fun webdavUser(context: Context): String =
        prefs(context).getString("webdavUser", "") ?: ""

    fun setWebdavUser(context: Context, v: String) {
        prefs(context).edit().putString("webdavUser", v).apply()
    }

    fun webdavPass(context: Context): String =
        SecretStore.decrypt(context, prefs(context).getString("webdavPass", "") ?: "") ?: ""

    fun setWebdavPass(context: Context, v: String) {
        prefs(context).edit().putString("webdavPass", SecretStore.encrypt(context, v)).apply()
    }

    // ---------- TTS 朗读 ----------
    // 引擎包名（空串 = 系统默认引擎）
    fun ttsEngine(context: Context): String =
        prefs(context).getString("ttsEngine", "") ?: ""

    fun setTtsEngine(context: Context, v: String) {
        prefs(context).edit().putString("ttsEngine", v).apply()
    }

    fun ttsRate(context: Context): Float =
        prefs(context).getFloat("ttsRate", 1.0f)

    fun setTtsRate(context: Context, v: Float) {
        prefs(context).edit().putFloat("ttsRate", v).apply()
    }

    fun ttsPitch(context: Context): Float =
        prefs(context).getFloat("ttsPitch", 1.0f)

    fun setTtsPitch(context: Context, v: Float) {
        prefs(context).edit().putFloat("ttsPitch", v).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}
