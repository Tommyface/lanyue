package io.lanread.app.sync

/**
 * 同步结果的四个计数（L1-4 结果 UI 唯一的数据来源）。
 *
 * | 计数 | 来自 | 用户怎么理解 |
 * | --- | --- | --- |
 * | 推送 `pushed` | `outcome.uploadedFiles` | 本机改动写到了云端几个分片 |
 * | 拉取 `pulled` | `outcome.downloadedFiles` | 从云端读下来几个分片 |
 * | 删除 `deleted` | `outcome.deletedFiles` | 云端有几个分片被清掉（本地删书仍不传播，见 L1-2 边界） |
 * | 冲突 `conflicts` | `MergeStats.conflictDetails.size` | 有几处需要人看一眼的分歧 |
 *
 * 四个数字互不重叠：分片被重传时只落进 `pushed`，不会同时算 `pulled`。
 * 所以 `pushed + pulled + deleted` 就是「本次真正传输的分片数」，
 * 与 L1-2 的验收口径（连续两次同步第二次为 0）一致。
 *
 * L2-1 追加的 `resolved` 不属于「四个计数」，它是第五个数：
 * 本轮有几处分歧**按用户先前选择自动消化**了。刻意不并进 `conflicts` ——
 * 用户看到「冲突 3」会以为还要处理三件事，而其中两件其实已经按他的意思定了。
 */
data class SyncCounters(
    val pushed: Int = 0,
    val pulled: Int = 0,
    val deleted: Int = 0,
    val conflicts: Int = 0,
    /** 按已保存的裁决自动处理掉的分歧数（不进冲突数）。 */
    val resolved: Int = 0,
    /**
     * L2-3：被墓碑删掉的实体数（书 + 书源）。
     *
     * 与 [deleted] 严格区分：[deleted] 是「云端少了一个分片」，
     * 是传输层的事实；这里是「书架少了一本书」，是用户能感知的事实。
     * 两者混在一起会让历史列表出现「删除了 3」而书架一本没少。
     */
    val deletedEntities: Int = 0,
) {
    val transferred: Int get() = pushed + pulled + deleted

    val isZeroTransfer: Boolean get() = transferred == 0
}

/**
 * 已经「排版好」的结果视图模型。
 *
 * 把文案生成从 Composable 里抽出来，是为了让这些规则能用纯 JVM 单测锁住：
 * 「0 传输怎么措辞」「有冲突时提示怎么写」「失败和成功的颜色分支」都属于
 * 一改就容易悄悄退化的地方，不该只在真机上肉眼验收。
 */
data class SyncResultView(
    val action: SyncAction,
    /** 主标题，如「已合并两端改动」。 */
    val headline: String,
    /** 次要说明，如「本次传输 4 个分片 · 云端共 42 个分片」。 */
    val detail: String,
    val counters: SyncCounters,
    /** 冲突提示；为 null 表示不显示冲突入口。 */
    val conflictHint: String? = null,
    /** 同步引擎给出的原始说明，展开「详情」时原样展示。 */
    val rawMessage: String = "",
    val finishedAt: Long = 0L,
    val syncId: String = "",
    val isFailure: Boolean = false,
) {
    val showCounters: Boolean get() = !isFailure
    val hasConflicts: Boolean get() = counters.conflicts > 0
}

/**
 * 把同步结果翻译成 UI 文案。
 *
 * 这里不碰 Android、不碰 Compose、不碰文件系统 —— 三条输入（outcome / record / 错误消息），
 * 一条输出，单测直接断言字符串。
 */
object SyncResultPresenter {

    private const val NO_CONFLICT_HINT = "无冲突"

    fun from(outcome: IncrementalOutcome): SyncResultView =
        from(
            action = outcome.action,
            rawMessage = outcome.message,
            counters = SyncCounters(
                pushed = outcome.uploadedFiles,
                pulled = outcome.downloadedFiles,
                deleted = outcome.deletedFiles,
                conflicts = outcome.stats?.conflictDetails?.size ?: 0,
                resolved = outcome.stats?.resolvedConflicts ?: 0,
                deletedEntities = outcome.propagatedDeletions,
            ),
            totalFiles = outcome.totalFiles,
            localApplied = outcome.localApplied,
            conflicts = outcome.stats?.conflictDetails.orEmpty(),
        )

    /** 从落盘存根还原（进程重启后设置页仍能显示上次结果）。 */
    fun from(record: SyncConflictRecord): SyncResultView =
        from(
            action = parseAction(record.actionName),
            rawMessage = record.message,
            counters = record.counters,
            totalFiles = record.totalFiles,
            localApplied = record.localApplied,
            conflicts = record.conflicts,
            finishedAt = record.finishedAt,
            syncId = record.syncId,
        )

    fun failure(message: String): SyncResultView = SyncResultView(
        action = SyncAction.NO_CHANGE,
        headline = "同步失败",
        detail = message.ifBlank { "原因未知，可稍后重试" },
        counters = SyncCounters(),
        conflictHint = null,
        rawMessage = message,
        isFailure = true,
    )

    private fun from(
        action: SyncAction,
        rawMessage: String,
        counters: SyncCounters,
        totalFiles: Int,
        localApplied: Boolean,
        conflicts: List<SyncConflict>,
        finishedAt: Long = 0L,
        syncId: String = "",
    ): SyncResultView {
        val headline = when (action) {
            SyncAction.CREATED -> "首次备份完成"
            SyncAction.UPLOADED -> "已推送本地改动"
            SyncAction.PULLED -> "已拉取云端改动"
            SyncAction.MERGED -> "已合并两端改动"
            SyncAction.NO_CHANGE -> "云端已是最新"
        }

        val detail = buildString {
            if (counters.isZeroTransfer) {
                append("本次 0 传输")
            } else {
                append("本次传输 ${counters.transferred} 个分片")
                append("（推送 ${counters.pushed} / 拉取 ${counters.pulled}")
                if (counters.deleted > 0) append(" / 清理 ${counters.deleted} 个空分片")
                append("）")
            }
            // 实体删除单独说一句：分片数是传输量，用户真正关心的是「书架少了几本」
            if (counters.deletedEntities > 0) append(" · 删除 ${counters.deletedEntities} 项")
            if (totalFiles > 0) append(" · 云端共 $totalFiles 个分片")
            if (localApplied) append(" · 已应用到本地书架")
            if (counters.resolved > 0) append(" · ${counters.resolved} 条分歧按你上次的选择处理")
        }

        val hint = when {
            counters.conflicts <= 0 -> null
            conflicts.any { !it.hasRecord } -> "有 ${counters.conflicts} 项冲突，其中部分未留下副本（仅记录说明）"
            else -> "有 ${counters.conflicts} 项冲突，已保留双方较新数据，点开可查看两端原始记录"
        }

        return SyncResultView(
            action = action,
            headline = headline,
            detail = detail,
            counters = counters,
            conflictHint = hint,
            rawMessage = rawMessage.ifBlank { detail },
            finishedAt = finishedAt,
            syncId = syncId,
        )
    }

    private fun parseAction(name: String): SyncAction =
        runCatching { SyncAction.valueOf(name) }.getOrDefault(SyncAction.NO_CHANGE)

    /** 供「无冲突时也显示一行灰字」的场景使用，避免 UI 里再写一遍字符串。 */
    fun conflictSummary(counters: SyncCounters): String =
        if (counters.conflicts <= 0) NO_CONFLICT_HINT else "${counters.conflicts} 项冲突"
}
