package io.lanread.app.sync

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 一次同步在历史列表里的一条记录（L2-2）。
 *
 * ## 为什么不直接复用 [SyncConflictRecord]
 *
 * [SyncConflictRecord] 里带着 `conflicts` 的两端原始 JSON，一条冲突几十 KB；
 * 而冲突目录只保留最近 3 次（L1-4 的存储策略）。如果历史列表直接引用那些记录：
 *
 * 1. 列表只能看到 3 条，还不够用户判断「同步到底稳不稳定」；
 * 2. 想留 20 条，就得把 20 份冲突 JSON 一起搬过来，磁盘白白涨十几倍。
 *
 * 所以历史条目只记**可数的东西**：动作、四个计数、`resolved`、失败原因、一句话 message。
 * 冲突本体留在 [SyncConflictStore] 自己的 3 份副本里，要看细节从条目跳过去；
 * 副本已被清理时列表明确显示「详情已清理」，而不是给一个点进去报错的入口。
 *
 * `syncId` 与冲突目录同名，是两套存储之间的唯一连接点。
 */
@Serializable
data class SyncHistoryEntry(
    val syncId: String,
    val finishedAt: Long,
    /** [SyncAction] 的 name，序列化用字符串，枚举改名不影响旧记录。 */
    val actionName: String = SyncAction.NO_CHANGE.name,
    val message: String = "",
    val pushed: Int = 0,
    val pulled: Int = 0,
    val deleted: Int = 0,
    val totalFiles: Int = 0,
    val localApplied: Boolean = false,
    /** 本轮需要人处理的冲突条数。 */
    val conflicts: Int = 0,
    /** 本轮按用户先前选择自动消化掉的分歧条数（L2-1）。 */
    val resolved: Int = 0,
    /**
     * 是否为失败记录。
     *
     * 失败没有 [SyncConflictRecord]（异常直接抛出，没走到落盘），但「上次同步是几点失败的」
     * 恰恰是用户最需要看到的信息之一，所以历史单独接受失败条目。
     */
    val failed: Boolean = false,
    val errorMessage: String = "",
    /** L2-3：本轮按墓碑传播的删除数（书 + 书源），与 `deleted`（分片数）不同。 */
    val deletedEntities: Int = 0,
) {

    val counters: SyncCounters
        get() = SyncCounters(
            pushed = pushed,
            pulled = pulled,
            deleted = deleted,
            conflicts = conflicts,
            resolved = resolved,
            deletedEntities = deletedEntities,
        )

    companion object {

        fun of(record: SyncConflictRecord): SyncHistoryEntry = SyncHistoryEntry(
            syncId = record.syncId,
            finishedAt = record.finishedAt,
            actionName = record.actionName,
            message = record.message,
            pushed = record.pushed,
            pulled = record.pulled,
            deleted = record.deleted,
            totalFiles = record.totalFiles,
            localApplied = record.localApplied,
            conflicts = record.conflictCount,
            resolved = record.resolved,
            deletedEntities = record.deletedEntities,
        )

        fun failure(syncId: String, finishedAt: Long, message: String): SyncHistoryEntry =
            SyncHistoryEntry(
                syncId = syncId,
                finishedAt = finishedAt,
                actionName = SyncAction.NO_CHANGE.name,
                message = message,
                failed = true,
                errorMessage = message,
            )
    }
}

/**
 * 历史文件的读写规则（纯 JVM，可在单测里用临时目录直接跑）。
 *
 * ## 一个文件而不是一个目录
 *
 * 历史条目只有一两百字节，20 条也就几 KB，不需要按次分目录。
 * 单文件的好处是「读取一次就是一份完整列表」，不用扫目录、不用担心半写状态；
 * 写入用「临时文件 + rename」，避免进程被杀时留下半截 JSON。
 *
 * ## 保留 20 条
 *
 * 与冲突副本的「3 次」是两个量级的需求：副本是给人逐条读的原始数据，看 3 次足够；
 * 历史是给人看趋势的（是不是每次都在传文件、有没有连续失败），20 条能覆盖一个月的日常使用。
 */
internal object SyncHistoryFiles {

    private const val FILE_NAME = "sync-history.json"
    private const val VERSION = 1

    /** 保留的条数上限。 */
    const val KEEP = 20

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    @Serializable
    private data class Payload(
        val version: Int = VERSION,
        val entries: List<SyncHistoryEntry> = emptyList(),
    )

    fun file(root: File): File = File(root, FILE_NAME)

    /**
     * 按完成时间倒序读取。
     *
     * 任何异常（文件不存在、JSON 坏了、字段类型不对）一律返回空列表：
     * 历史只是展示用的辅助信息，读不出来最多是没有历史，绝不能让同步流程失败。
     */
    fun list(root: File, keep: Int = KEEP): List<SyncHistoryEntry> {
        val raw = runCatching { file(root).readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val payload = runCatching {
            json.decodeFromString(Payload.serializer(), raw)
        }.getOrNull() ?: return emptyList()
        return payload.entries
            .distinctBy { it.syncId }
            .sortedByDescending { it.finishedAt }
            .take(keep)
    }

    /**
     * 追加一条并返回写入后的列表（已按 [keep] 截断）。
     *
     * 同 `syncId` 覆盖而不是并排：一次同步只应该有一条记录，
     * 重复调用 [append] 的场景（比如失败重试后补写）不应该在列表里出现两行。
     */
    fun append(root: File, entry: SyncHistoryEntry, keep: Int = KEEP): List<SyncHistoryEntry> {
        // distinctBy 会保留「先出现」的那条，也就是旧记录；重试补写的内容就永远覆盖不上。
        // 这里先按 syncId 剔掉旧行，再把新记录追加到末尾，语义才是「后来者为准」。
        val merged = (list(root, Int.MAX_VALUE).filterNot { it.syncId == entry.syncId } + entry)
            .sortedByDescending { it.finishedAt }
            .take(keep)

        runCatching {
            if (!root.exists()) root.mkdirs()
            val target = file(root)
            val tmp = File(root, "$FILE_NAME.tmp")
            tmp.writeText(
                json.encodeToString(Payload.serializer(), Payload(entries = merged)),
                Charsets.UTF_8,
            )
            // rename 在部分文件系统上不能覆盖已有文件，失败时退化为直接覆盖
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
        return merged
    }

    fun clear(root: File) {
        runCatching { file(root).delete() }
    }
}

/**
 * [SyncHistoryFiles] 的 Android 侧薄封装：只负责拼 `filesDir` 与生成唯一 syncId。
 *
 * 与 L1-4 的 [SyncConflictStore] 同样的分层理由：规则留在纯 JVM 层，单测不必拉 Robolectric。
 */
object SyncHistoryStore {

    fun root(context: Context): File = context.applicationContext.filesDir

    fun list(context: Context): List<SyncHistoryEntry> =
        runCatching { SyncHistoryFiles.list(root(context)) }.getOrDefault(emptyList())

    fun latest(context: Context): SyncHistoryEntry? = list(context).firstOrNull()

    /** 从一次成功（或已落盘）的同步记录补写历史；`syncId` 复用冲突目录的名字。 */
    fun record(context: Context, record: SyncConflictRecord): List<SyncHistoryEntry> =
        runCatching {
            SyncHistoryFiles.append(root(context), SyncHistoryEntry.of(record))
        }.getOrDefault(emptyList())

    /**
     * 记一条失败。
     *
     * `syncId` 加 `-f` 后缀：失败没有冲突目录，若与同一毫秒的成功记录同名，
     * 列表按 syncId 去重时会把成功那条吞掉。后缀保证两者并存，且不影响按时间排序。
     */
    fun recordFailure(
        context: Context,
        message: String,
        now: Long = System.currentTimeMillis(),
    ): SyncHistoryEntry {
        val root = root(context)
        val existing = runCatching { SyncHistoryFiles.list(root, Int.MAX_VALUE) }
            .getOrDefault(emptyList())
            .map { it.syncId }
            .toSet()
        var id = "$now-f"
        var n = 2
        while (id in existing) {
            id = "$now-f$n"
            n++
        }
        val entry = SyncHistoryEntry.failure(id, now, message.ifBlank { "原因未知" })
        runCatching { SyncHistoryFiles.append(root, entry) }
        return entry
    }

    /** 某次同步的冲突详情是否还在（冲突目录只留 3 次）。 */
    fun copiesAvailable(context: Context, syncId: String): Boolean =
        runCatching { SyncConflictStore.byId(context, syncId) != null }.getOrDefault(false)

    /** 只给「重置同步」这类显式操作使用。 */
    fun clear(context: Context) {
        runCatching { SyncHistoryFiles.clear(root(context)) }
    }
}
