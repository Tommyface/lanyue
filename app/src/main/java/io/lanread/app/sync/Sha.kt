package io.lanread.app.sync

import java.nio.charset.StandardCharsets

/**
 * 内容哈希：SHA-256 前 8 位十六进制，够用且便于肉眼比对日志。
 *
 * L2-9 清理时从已移除的 `SyncBaseline.kt` 里抽出来单独成文件：基线本身随整库链路一起删掉了，
 * 但这个哈希被备份分片布局、清单指纹、冲突决策指纹等新链路大量复用。
 */
object Sha {
    fun hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(8)
        for (i in 0 until 4) {
            sb.append(String.format("%02x", digest[i]))
        }
        return sb.toString()
    }

    fun hex(text: String): String = hex(text.toByteArray(StandardCharsets.UTF_8))
}
