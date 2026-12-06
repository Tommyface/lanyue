package io.lanread.app.sync

import android.content.Context
import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * L2-1：用户对一条冲突的裁决。
 *
 * 只做两件事，不做第三件：
 * 1. **改下一次合并的输入** —— 同一处分歧不再反复上报；
 * 2. **给 UI 一个可读的状态** —— 副页面能显示「已保留本地」。
 *
 * 刻意**不**做的事：把选择写进云端备份 JSON。理由有三个：
 * - 会污染 [io.lanread.app.source.BackupData] 的 schema，旧客户端读到未知字段只能忽略，
 *   等于把「用户意图」交给一个可能被降级丢弃的位置；
 * - 选择是**本机行为**，A 机想留本地名、B 机完全可以想留云端名，写进共享数据会互相覆盖；
 * - 写进备份会改变分片哈希，凭空制造一次全量差异，破坏「第二次同步 0 传输」的验收口径。
 */
@Serializable
enum class ConflictChoice(val label: String) {
    KEEP_LOCAL("保留本地"),
    KEEP_REMOTE("保留云端"),
}

/**
 * 一条已保存的裁决。
 *
 * ## 为什么带两侧指纹
 *
 * 只按 key 记忆选择会把冲突「永久钉死」：用户这次选了「保留云端」，下周在本地改了名，
 * 引擎仍会拿旧裁决把名字改回去 —— 那不是解决冲突，是另一种静默覆盖。
 *
 * 因此裁决只对**它当时看到的那一对值**有效：
 * - 两端值与 [localFingerprint] / [remoteFingerprint] 都一致 → 沿用；
 * - 任一端变了 → 视为新分歧，重新上报，让用户再选一次。
 *
 * 指纹不是安全哈希，只用来判断「是不是同一对值」，所以复用短哈希 [Sha] 即可。
 */
@Serializable
data class ConflictDecision(
    /** 对应 [SyncConflict.key]，由合并判重键生成。 */
    val key: String,
    val choice: ConflictChoice,
    /** 裁决时本地一侧的值指纹（书名 trim 后的原文 / 书源 json 的短哈希）。 */
    val localFingerprint: String = "",
    /** 裁决时云端一侧的值指纹。 */
    val remoteFingerprint: String = "",
    val decidedAt: Long = 0L,
    /** 作出裁决的那次同步 id，便于排查「这个选择是哪一轮留下的」。 */
    val syncId: String = "",
    /** 当条冲突的中文说明，只用于诊断文件可读性，不参与判断。 */
    val summary: String = "",
) {

    /** 这对值是否仍是裁决时的那一对。 */
    fun matches(local: String?, remote: String?): Boolean =
        local != null && remote != null &&
            local == localFingerprint && remote == remoteFingerprint
}

/** 冲突值的指纹计算。纯 JVM，无 Android 依赖，单测可直接跑。 */
object ConflictFingerprint {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 书名分歧的「值」就是书名本身；trim 掉两端空白，避免格式化差异被当成改名。 */
    fun bookTitle(recordJson: String?): String? =
        decode(recordJson, BookEntity.serializer())?.title?.trim()

    /** 书源分歧的「值」是 json 本体；长文本取短哈希，落盘文件不至于膨胀。 */
    fun sourceDef(recordJson: String?): String? {
        val body = decode(recordJson, SourceEntity.serializer())?.json ?: return null
        return sourceBody(body)
    }

    /**
     * 只有本体、没有外层记录的指纹（合并与拉取路径手上就是 `SourceEntity.json` 字符串）。
     * 空白内容视作「没有值」返回 null，避免把空书源当成一次分歧。
     */
    fun sourceBody(body: String?): String? {
        val trimmed = body?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return Sha.hex(trimmed)
    }

    /**
     * 把副本里的书籍记录还原成对象。裁决要写回本地库，必须先拿到当时的字段值。
     * 解析失败返回 null —— 说明副本是坏文本，不能拿来覆盖数据。
     */
    fun bookRecord(recordJson: String?): BookEntity? = decode(recordJson, BookEntity.serializer())

    /** 同上，书源一侧。 */
    fun sourceRecord(recordJson: String?): SourceEntity? =
        decode(recordJson, SourceEntity.serializer())

    /**
     * L2-4：删除冲突的「本地值」= 阅读进度。
     *
     * 用 `lastReadAt|chapterIndex` 而不是整条书籍记录：书名、封面这类字段跟题无关，
     * 把它们算进指纹会让「改了封面的同一本书」被当成新分歧，重新问一次。
     * 反过来，用户只要再多读一章，指纹就变 —— 这是想要的：读得越多，越不该被静默删掉。
     */
    fun progress(recordJson: String?): String? {
        val book = decode(recordJson, BookEntity.serializer()) ?: return null
        if (book.lastReadAt <= 0L) return null
        return "${book.lastReadAt}|${book.chapterIndex}"
    }

    /** L2-4：删除冲突的「云端值」= 墓碑里的删除时刻。 */
    fun deletionStamp(tombstone: Tombstone): String = "deleted@${tombstone.deletedAt}"

    /** 从副本里的墓碑 JSON 反算云端指纹；解析不了返回 null，UI 就不给按钮。 */
    fun deletionStamp(recordJson: String?): String? {
        val tombstone = decode(recordJson, Tombstone.serializer()) ?: return null
        return deletionStamp(tombstone)
    }

    /** 把副本里的墓碑记录还原成对象。 */
    fun deletionRecord(recordJson: String?): Tombstone? = decode(recordJson, Tombstone.serializer())

    /**
     * 一条冲突的两侧指纹。任一侧解析失败返回 null ——
     * 调用方据此禁用「保留…」按钮，而不是让用户点完发现什么都没发生。
     */
    fun of(conflict: SyncConflict): Pair<String, String>? {
        val local: String?
        val remote: String?
        when (conflict.kind) {
            SyncConflictKind.BOOK_TITLE -> {
                local = bookTitle(conflict.localRecord)
                remote = bookTitle(conflict.remoteRecord)
            }
            SyncConflictKind.SOURCE_DEF -> {
                local = sourceDef(conflict.localRecord)
                remote = sourceDef(conflict.remoteRecord)
            }
            SyncConflictKind.DELETE_PROGRESS -> {
                local = progress(conflict.localRecord)
                remote = deletionStamp(conflict.remoteRecord)
            }
        }
        return if (local != null && remote != null) local to remote else null
    }

    private fun <T> decode(text: String?, serializer: KSerializer<T>): T? {
        if (text.isNullOrBlank()) return null
        return runCatching { json.decodeFromString(serializer, text) }.getOrNull()
    }
}

/** 裁决文件的落盘格式。`version` 留给以后改结构时做兼容判断。 */
@Serializable
internal data class ConflictDecisionFile(
    val version: Int = 1,
    val decisions: List<ConflictDecision> = emptyList(),
)

/**
 * 裁决文件的读写规则（纯 JVM）。
 *
 * 路径刻意放在 `filesDir/sync-decisions.json`，**不能**放进 `sync-conflicts/<syncId>/`：
 * 那个目录按「只保留最近 3 次」整目录删除，裁决要是跟着副本一起被清掉，
 * 下一轮同步就会把用户已经解决的问题原样再报一次。
 *
 * 所有方法都不抛异常：裁决存不上最多多报一次冲突，不能让一次同步失败。
 */
internal object ConflictDecisionFiles {

    /** 最多记住多少条。冲突本身很少，200 条足够覆盖几年；超出的按裁决时间淘汰。 */
    private const val KEEP = 200

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun load(file: File): Map<String, ConflictDecision> {
        if (!file.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString(ConflictDecisionFile.serializer(), file.readText(Charsets.UTF_8))
                .decisions
                .associateBy { it.key }
        }.getOrDefault(emptyMap())
    }

    /** 写入一条裁决（同 key 覆盖），返回写入后的完整视图。 */
    fun put(file: File, decision: ConflictDecision): Map<String, ConflictDecision> {
        val next = load(file).toMutableMap()
        next[decision.key] = decision
        val kept = next.values
            .sortedByDescending { it.decidedAt }
            .take(KEEP)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                json.encodeToString(
                    ConflictDecisionFile.serializer(),
                    ConflictDecisionFile(decisions = kept),
                ),
                Charsets.UTF_8,
            )
        }
        return kept.associateBy { it.key }
    }

    fun clear(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }
}

/**
 * [ConflictDecisionFiles] 的 Android 侧薄封装。
 *
 * 与 [SyncConflictStore] 分成两层是同一个理由：落盘规则要能在纯 JVM 单测里跑，
 * Android 这层只负责拼 `filesDir`。
 */
object SyncConflictDecisionStore {

    private const val NAME = "sync-decisions.json"

    fun file(context: Context): File = File(context.applicationContext.filesDir, NAME)

    fun load(context: Context): Map<String, ConflictDecision> =
        runCatching { ConflictDecisionFiles.load(file(context)) }.getOrDefault(emptyMap())

    fun put(context: Context, decision: ConflictDecision): Map<String, ConflictDecision> =
        runCatching { ConflictDecisionFiles.put(file(context), decision) }.getOrDefault(emptyMap())

    /** 只给「重置同步」这类显式操作使用；正常流程永远不清，否则用户的选择会白丢。 */
    fun clear(context: Context) {
        ConflictDecisionFiles.clear(file(context))
    }
}
