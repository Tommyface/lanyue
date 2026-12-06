package io.lanread.app.sync

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 冲突副本的落盘规则（纯 JVM 部分，可在单测里直接用临时目录跑）。
 *
 * ## 目录结构
 * ```
 * filesDir/sync-conflicts/
 *   1733500000000/               ← 一次同步一个目录（syncId = 完成时间戳）
 *     index.json                 ← SyncConflictRecord（计数 + 冲突说明 + 副本文件名）
 *     01-book_title.txt          ← 第 1 条冲突的两端原始记录
 *     02-source_def.txt
 *   1733490000000/
 * ```
 *
 * ## 两条设计取舍
 *
 * 1. **副本是文本不是 JSON**：给人看的东西不该强迫他用 JSON 阅读器。
 *    里面按「说明 / 本地版本 / 云端版本」分段，直接 TextView 等宽字体就能读。
 * 2. **只留最近 3 次**：冲突目录和 `sync-snapshots` 一样属于诊断信息，
 *    无上限增长会把应用私有目录撑大；冲突超过 3 次之前的也已经没有回看价值。
 *
 * 所有公开方法都不抛异常：落盘失败只是「看不到详情」，不能因此让一次成功的同步变成失败。
 */
internal object ConflictFiles {

    private const val INDEX = "index.json"
    private const val KEEP = 3

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /** 写一次同步的结果，返回填好 [SyncConflict.copyName] 的记录。 */
    fun save(root: File, record: SyncConflictRecord): SyncConflictRecord {
        val dir = File(root, record.syncId)
        if (!dir.exists()) dir.mkdirs()
        val stamped = record.copy(
            conflicts = record.conflicts.mapIndexed { index, conflict ->
                val name = "%02d-%s.txt".format(index + 1, conflict.kind.name.lowercase())
                runCatching { File(dir, name).writeText(copyText(conflict), Charsets.UTF_8) }
                conflict.copy(copyName = name)
            },
        )
        File(dir, INDEX).writeText(
            json.encodeToString(SyncConflictRecord.serializer(), stamped),
            Charsets.UTF_8,
        )
        prune(root)
        return stamped
    }

    /** 按完成时间倒序返回全部记录（坏掉的 index 直接跳过，不影响其他记录）。 */
    fun list(root: File): List<SyncConflictRecord> =
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { readIndex(it) }
            ?.sortedByDescending { it.finishedAt }
            ?: emptyList()

    fun latest(root: File): SyncConflictRecord? = list(root).firstOrNull()

    fun byId(root: File, syncId: String): SyncConflictRecord? =
        readIndex(File(root, syncId))

    /** 读一条冲突的副本原文；没有副本时返回 null（UI 退化成只显示 summary）。 */
    fun readCopy(root: File, record: SyncConflictRecord, conflict: SyncConflict): String? {
        val name = conflict.copyName ?: return null
        val file = File(File(root, record.syncId), name)
        if (!file.exists()) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    /** 保留最近 [KEEP] 次，其余整目录删除。 */
    private fun prune(root: File) {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        val ordered = dirs.sortedByDescending { dir ->
            readIndex(dir)?.finishedAt ?: dir.name.toLongOrNull() ?: 0L
        }
        ordered.drop(KEEP).forEach { stale -> runCatching { stale.deleteRecursively() } }
    }

    private fun readIndex(dir: File): SyncConflictRecord? {
        val file = File(dir, INDEX)
        if (!file.exists()) return null
        return runCatching {
            json.decodeFromString(SyncConflictRecord.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    /** 副本正文：先一句话说明，再分段贴两端原始记录。 */
    private fun copyText(conflict: SyncConflict): String = buildString {
        appendLine("说明：${conflict.summary}")
        appendLine("类别：${conflict.kind.label}")
        appendLine()
        appendLine("──────── 本地版本 ────────")
        appendLine(conflict.localRecord ?: "（未取到本地记录）")
        appendLine()
        appendLine("──────── 云端版本 ────────")
        appendLine(conflict.remoteRecord ?: "（未取到云端记录）")
    }
}

/**
 * [ConflictFiles] 的 Android 侧薄封装：只负责把 `filesDir` 拼出来。
 *
 * 拆两层是为了让上面那套落盘/保留/容错逻辑能在纯 JVM 单测里跑完，
 * 不必为了测一个文件名规则去拉 Robolectric。
 */
object SyncConflictStore {

    private const val DIR = "sync-conflicts"

    fun root(context: Context): File =
        File(context.applicationContext.filesDir, DIR)

    /** 生成一个新的 syncId；同一毫秒内重复调用会追加序号，保证目录唯一且仍可按名排序。 */
    fun newId(context: Context, now: Long = System.currentTimeMillis()): String {
        val root = root(context)
        var id = now.toString()
        var suffix = 2
        while (File(root, id).exists()) {
            id = "$now-$suffix"
            suffix++
        }
        return id
    }

    fun save(context: Context, record: SyncConflictRecord): SyncConflictRecord =
        runCatching { ConflictFiles.save(root(context), record) }.getOrDefault(record)

    fun latest(context: Context): SyncConflictRecord? =
        runCatching { ConflictFiles.latest(root(context)) }.getOrNull()

    fun byId(context: Context, syncId: String): SyncConflictRecord? =
        runCatching { ConflictFiles.byId(root(context), syncId) }.getOrNull()

    fun readCopy(context: Context, record: SyncConflictRecord, conflict: SyncConflict): String? =
        runCatching { ConflictFiles.readCopy(root(context), record, conflict) }.getOrNull()
}
