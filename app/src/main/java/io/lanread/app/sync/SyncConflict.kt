package io.lanread.app.sync

import kotlinx.serialization.Serializable

/**
 * 冲突类别（L1-4 / L2-4）。
 *
 * 前两类来自 [BackupMerger]：其余实体都能无歧义收敛（分组/规则是并集，进度取较大章节号，
 * 换源映射按 bookUrl 对齐取较大值），真正「两种都合理、必须让人看一眼」的只有
 * 书名分歧和书源定义分歧。
 *
 * 第三类是 L2-4 加的：一端删书、另一端删除后还在读。它不属于字段合并，
 * 而是「这本书该不该存在」的问题，由 [DeletionProgressGuard] 在合并之前检出。
 */
@Serializable
enum class SyncConflictKind {
    BOOK_TITLE,
    SOURCE_DEF,
    /**
     * L2-4：一端删了这本书，另一端在删除之后还在读它。
     *
     * 这不是「哪个字段取谁」的分歧，而是「这本书该不该存在」的分歧 ——
     * 合并器无从判断，只能由用户拍板。见 [DeletionProgressGuard]。
     */
    DELETE_PROGRESS;

    /** 给 UI 和副本文件用的中文短标签。 */
    val label: String
        get() = when (this) {
            BOOK_TITLE -> "书名分歧"
            SOURCE_DEF -> "书源定义分歧"
            DELETE_PROGRESS -> "删除与进度冲突"
        }

    /**
     * 这一类冲突的「保留本地 / 保留云端」在用户眼里其实是别的意思。
     *
     * 书名/书源是可以并排比较的两个值，删除冲突则是「留着」和「删掉」两种动作，
     * 按钮直接写「保留本地」会让人以为是选书名。所以标签按类别走，裁决值不变。
     */
    fun localLabel(): String = if (this == DELETE_PROGRESS) "保留这本书" else "保留本地"

    fun remoteLabel(): String = if (this == DELETE_PROGRESS) "按云端删除" else "保留云端"

    /**
     * 已裁决状态下显示的动作，供「已××」这种过去式文案使用。
     *
     * 不复用 [ConflictChoice.label]：那个写的是「保留本地 / 保留云端」，
     * 用在这里会变成「已保留云端」，而删除冲突里用户其实选的是「按云端删除」——
     * 意思一样但读起来像没删，容易被误解。
     */
    fun decidedLabel(choice: ConflictChoice): String = when (choice) {
        ConflictChoice.KEEP_LOCAL -> localLabel()
        ConflictChoice.KEEP_REMOTE -> remoteLabel()
    }
}

/**
 * 一条结构化冲突。
 *
 * ## 为什么不是继续用 `MergeStats.conflicts: List<String>`
 *
 * L1-1 只要求「冲突不静默」，一行中文文案够用。L1-4 要「冲突副本可查看」，
 * 就必须知道**冲突双方各自的原始记录**才能给用户看差异 —— 从中文文案里
 * 反解析书名和书源是不可能的，所以从 L1-4 起在 [MergeStats] 里并列一份结构化字段，
 * 原来的 `conflicts` 字符串列表原样保留（既有测试、既有文案都不动）。
 *
 * ## 副本不落 Room 的原因
 *
 * 冲突是「一次性诊断信息」，不是业务数据：用户看完就可以不管它。
 * 落 Room 要迁移、要清理策略；落文件只要目录保留最近几次即可，删掉也不影响同步正确性。
 * 因此 [localRecord]/[remoteRecord] 是已经序列化好的 JSON 文本，[copyName] 是落盘后的文件名。
 */
@Serializable
data class SyncConflict(
    val kind: SyncConflictKind,
    /** 与 [MergeStats.conflicts] 完全一致的中文说明，UI 直接展示。 */
    val summary: String,
    /** 本地一侧的原始记录（格式化 JSON），取不到时为 null。 */
    val localRecord: String? = null,
    /** 云端一侧的原始记录（格式化 JSON），取不到时为 null。 */
    val remoteRecord: String? = null,
    /** 落盘后的副本文件名（如 `01-book_title.txt`），未落盘为 null。 */
    val copyName: String? = null,
    /**
     * L2-1：跨轮次稳定的冲突标识（如 `book|1|http://book/1`、`source|https://…`）。
     *
     * 用户的「保留本地 / 保留云端」选择要按这个 key 持久化，下一轮合并才能消费到；
     * 因此它必须由**合并判重键**生成，不能用 summary 文案（书名会变）或列表下标（每次同步顺序可能不同）。
     * 旧版本落盘的记录没有这个字段，反序列化后为空串 —— UI 会明确提示「需重新同步」而不是假装能解决。
     */
    val key: String = "",
) {

    /** 副本是否真的可点开 —— UI 用它决定要不要显示「查看」按钮。 */
    val hasRecord: Boolean
        get() = localRecord != null || remoteRecord != null

    /** 能否在 UI 上直接裁决：既要有稳定 key，也要有可解析的两端记录。 */
    val canResolve: Boolean
        get() = key.isNotBlank() && ConflictFingerprint.of(this) != null

    companion object {

        /** 删除冲突 key 的固定前缀，前缀 + mergeKey 构成稳定标识。 */
        const val DELETION_KEY_PREFIX: String = "delete|book|"

        /** 同一本书（type+uri 相同）两端标题不同。文案与 L1-1 逐字一致。 */
        fun bookTitle(
            localTitle: String,
            remoteTitle: String,
            localRecord: String? = null,
            remoteRecord: String? = null,
            key: String = "",
        ): SyncConflict = SyncConflict(
            kind = SyncConflictKind.BOOK_TITLE,
            summary = "《$localTitle》与《$remoteTitle》是同一本书但书名不同，已保留进度较新的一方",
            localRecord = localRecord,
            remoteRecord = remoteRecord,
            key = key,
        )

        /** 同一个 url 的书源，两端 json 本体不同。文案与 L1-1 逐字一致。 */
        fun sourceDef(
            name: String,
            localRecord: String? = null,
            remoteRecord: String? = null,
            key: String = "",
        ): SyncConflict = SyncConflict(
            kind = SyncConflictKind.SOURCE_DEF,
            summary = "书源「$name」两端定义不同，保留本地版本",
            localRecord = localRecord,
            remoteRecord = remoteRecord,
            key = key,
        )

        /**
         * 书籍冲突 key：直接用 [BackupMerger.bookKey] 的结果，保证「合并时怎么判重、裁决时就怎么找」。
         * 前后缀避免书源 url 恰好与书籍 key 撞车。
         */
        fun bookKey(mergeKey: String): String = "book|$mergeKey"

        /** 书源冲突 key：按 url 判重，与 [BackupMerger] 的书源规则一致。 */
        fun sourceKey(url: String): String = "source|${url.trim()}"

        /**
         * L2-4：删除 vs 进度冲突的 key。
         *
         * 刻意与 [bookKey] 不同前缀：同一本书可能同时有「书名分歧」和「删除冲突」，
         * 两种裁决必须能分别记住 —— 共用一个 key 会让用户解决一个就顺带抹掉另一个。
         */
        fun deletionKey(mergeKey: String): String = "$DELETION_KEY_PREFIX$mergeKey"

        /** 从 [deletionKey] 反解出合并判重键，用于在本地库定位那本书。 */
        fun mergeKeyOfDeletion(deletionKey: String): String = deletionKey.removePrefix(DELETION_KEY_PREFIX)

        /** 判断一个裁决 key 是否属于删除冲突。 */
        fun isDeletionKey(key: String): Boolean = key.startsWith(DELETION_KEY_PREFIX)

        /**
         * 一端删了、另一端删除之后还读过。
         *
         * @param deletedBy 产生墓碑的设备名，为空白时文案用「另一台设备」。
         * @param chapterIndex 本机最后读到的章节下标（0 起），只用于文案展示。
         * @param localRecord 本机这一侧的书籍记录 JSON（裁决时要按它写回或删除）。
         * @param remoteRecord 云端墓碑 JSON（提供删除时间与设备，指纹从它算）。
         */
        fun deleteProgress(
            localTitle: String,
            chapterIndex: Int,
            deletedBy: String,
            localRecord: String? = null,
            remoteRecord: String? = null,
            key: String = "",
        ): SyncConflict {
            val title = localTitle.trim().ifBlank { "未命名" }
            val where = deletedBy.trim().ifBlank { "另一台设备" }
            val progress = if (chapterIndex > 0) "（读到第 ${chapterIndex + 1} 章）" else ""
            return SyncConflict(
                kind = SyncConflictKind.DELETE_PROGRESS,
                summary = "$where 删除了《$title》，但本机在删除之后还读过它$progress。" +
                    "已先保留这本书，请确认是否真的要删除",
                localRecord = localRecord,
                remoteRecord = remoteRecord,
                key = key,
            )
        }
    }
}

/**
 * 一次同步的结果存根（L1-4）。
 *
 * 它既是落盘的索引（`index.json`），也是设置页「上次同步」卡片的数据源。
 * 刻意把计数摊平成字段而不是塞 [IncrementalOutcome]：进程重启后 UI 还要能显示上次结果，
 * 而 outcome 是内存对象，生命周期只有一轮同步。
 */
@Serializable
data class SyncConflictRecord(
    val syncId: String,
    val finishedAt: Long,
    /** [SyncAction] 的 name，序列化用字符串，避免枚举改名时反序列化失败。 */
    val actionName: String,
    val message: String = "",
    val pushed: Int = 0,
    val pulled: Int = 0,
    val deleted: Int = 0,
    val totalFiles: Int = 0,
    val localApplied: Boolean = false,
    val conflicts: List<SyncConflict> = emptyList(),
    /**
     * L2-1：本轮有几条分歧是**按用户上一次的选择**自动处理的，不算冲突。
     *
     * 单独记一个数而不是混进 `conflicts`，是因为两者对用户意味着不同的事：
     * `conflicts` 要人来做决定，`resolved` 只是「你上次的决定这次生效了」。
     * 旧记录反序列化时为 0，UI 走原有文案，不受影响。
     */
    val resolved: Int = 0,
    /**
     * L2-3：本轮按墓碑传播的删除数（书 + 书源）。
     *
     * 与 `deleted` 分开记：`deleted` 是「删掉的分片」，属于传输量；
     * 这里是「删掉的实体」，属于数据变化。混在一起会让「0 传输」的验收口径失真。
     */
    val deletedEntities: Int = 0,
) {
    val conflictCount: Int get() = conflicts.size

    /** 可直接展示的四个计数。 */
    val counters: SyncCounters
        get() = SyncCounters(
            pushed = pushed,
            pulled = pulled,
            deleted = deleted,
            conflicts = conflictCount,
            resolved = resolved,
            deletedEntities = deletedEntities,
        )
}
