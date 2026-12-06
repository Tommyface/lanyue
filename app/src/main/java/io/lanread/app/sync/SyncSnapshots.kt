package io.lanread.app.sync

import java.io.File

/**
 * 覆盖本地库之前落一份快照。
 *
 * 与 L1-1 的 `BackupSyncer.writeSnapshot` 是同一套规则（同目录、`pre-sync-` 前缀、只留最近几份），
 * 抽出来共用是为了一步同步的改造不至于变成两份会漂移的复制品。
 */
internal object SyncSnapshots {

    /** 保留份数：够回滚几次，又不至于把应用私有目录撑大。 */
    private const val KEEP = 3

    fun write(dir: File, text: String) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            File(dir, "pre-sync-${System.currentTimeMillis()}.json").writeText(text, Charsets.UTF_8)
            dir.listFiles()
                ?.filter { it.name.startsWith("pre-sync-") }
                ?.sortedByDescending { it.name }
                ?.drop(KEEP)
                ?.forEach { it.delete() }
        }
        // 快照失败不阻断同步：它只是回滚用的便利，不是同步正确性的前提
    }
}
