package io.lanread.app.ui

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.font.FontFamily
import io.lanread.app.data.Prefs
import io.lanread.app.reader.ReaderTuning
import java.io.File

/**
 * 第六批：自定义字体加载——SAF 导入的 .ttf/.otf 存于 filesDir/fonts，
 * 阅读正文与书架标题按 prefs 键 readerFontPath 选用；文件缺失/魔数无效时回退系统默认。
 */
object ReaderFont {
    const val IMPORTED_NAME = "custom.ttf"

    fun fontDir(context: Context): File = File(context.filesDir, "fonts").apply { mkdirs() }

    fun importedFile(context: Context): File = File(fontDir(context), IMPORTED_NAME)

    /** 校验并落盘 SAF 字体（覆盖旧文件）；返回是否成功 */
    fun importFromBytes(context: Context, bytes: ByteArray): Boolean {
        if (!ReaderTuning.isFontMagic(bytes)) return false
        return try {
            importedFile(context).writeBytes(bytes)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 校验 prefs 记录的字体：文件存在、可读且魔数有效才返回 Typeface，否则 null（回退默认） */
    fun loadTypeface(context: Context): Typeface? {
        val path = Prefs.readerFontPath(context)
        if (path.isBlank()) return null
        val f = File(path)
        if (!f.isFile || !f.canRead()) return null
        return try {
            val head = ByteArray(4)
            f.inputStream().use { it.read(head) }
            if (!ReaderTuning.isFontMagic(head)) return null
            Typeface.createFromFile(f)
        } catch (_: Exception) {
            null
        }
    }
}

/** 阅读页/书架标题共用的字体族：无自定义或无效时回退默认 */
@Composable
fun rememberReaderFontFamily(): FontFamily {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember {
        val tf = ReaderFont.loadTypeface(context)
        if (tf != null) FontFamily(tf) else FontFamily.Default
    }
}
