package io.lanread.app.sync

import io.lanread.app.source.BackupData

/**
 * L2-4 / L2-5：一轮同步内的墓碑裁决。
 *
 * 从 [IncrementalSyncEngine.syncOnce] 里抽出来的三段逻辑，语义原样保留：
 * - [absorbSourceRestores]：本机删过、现在库里又有的书源自动翻成恢复
 * - [applyConfirmedDeletions]：用户已确认「按云端删除」的裁决补成墓碑
 * - [absorbGuard]：会让本机丢进度的墓碑摘掉，并收集要报给用户的冲突
 *
 * 每轮同步新建一个实例（[IncrementalSyncEngine] 里的 [recoveredSources] 仍由引擎持有，
 * 因为三条主路径都要把它写进结果文案）。
 */
internal class TombstoneSettlement(
    private val rawLocal: BackupData,
    private val now: Long,
    private val device: String,
    private val decisions: Map<String, ConflictDecision>,
    private val recoveredSources: MutableSet<String>,
) {
    /** 本轮要给用户看的「删除 vs 进度」冲突（同一 key 只保留一条）。 */
    var deletionConflicts: List<SyncConflict> = emptyList()
        private set

    /** 本轮因用户选择「保留本地进度」而撤销的删除数。 */
    var autoRestored: Int = 0
        private set

    /**
     * L2-5：把「本机删过、现在库里又有」的书源自动翻成恢复。
     *
     * 判据全部在 [SourceResurrectGuard] 里，这里只负责落账与去重统计。
     * 必须在**每一次** merge 之后调用：云端带回来的墓碑照样可能压住本机刚加回来的源。
     */
    fun absorbSourceRestores(set: TombstoneSet): TombstoneSet {
        val urls = SourceResurrectGuard.detect(rawLocal.sources, set, device)
        if (urls.isEmpty()) return set
        recoveredSources.addAll(urls)
        return set.restoreSources(urls, at = now, device = device)
    }

    /**
     * 把「用户已确认按云端删除」的裁决补成墓碑。
     *
     * 只看裁决、不看当前书架：用户点完删除时本地书已经没了，
     * [DeletionProgressGuard.detect] 就再也看不见它，只能靠这条兜底把删除事实带出去。
     * 时间取「裁决那一刻」，这样用户日后重新加入（addedAt 更新）不会被误删。
     */
    fun applyConfirmedDeletions(set: TombstoneSet): TombstoneSet {
        if (decisions.isEmpty()) return set
        var next = set
        for (decision in decisions.values) {
            if (decision.choice != ConflictChoice.KEEP_REMOTE) continue
            if (!SyncConflict.isDeletionKey(decision.key)) continue
            val mergeKey = SyncConflict.mergeKeyOfDeletion(decision.key)
            if (mergeKey.isBlank()) continue
            val existing = next.tombstoneOf(TombstoneKind.BOOK, mergeKey)
            // 已有的删除记录足够用；但已有的若是「恢复」，必须被这次的裁决盖过去，
            // 否则用户点了「按云端删除」，云端那本书却因为恢复记录还在而留了下来。
            if (existing != null && !existing.restored) continue
            // 老版本记录的裁决没有 decidedAt：退回本轮时间，别造一条 1970 年的墓碑（会被 TTL 立刻清掉）
            val decidedAt = decision.decidedAt.takeIf { it > 0 } ?: now
            // 早就过了 TTL 的裁决不再补：那条删除该传播的窗口早过去了，
            // 补一条马上被 prune 掉的墓碑只会让每轮都白写一次盘
            if (now - decidedAt > TombstonePolicy.TTL_MILLIS) continue
            // 必须严格晚于已有的恢复记录：同一时刻恢复胜出，压不住就等于没删
            val deletedAt = maxOf(decidedAt, (existing?.deletedAt ?: 0L) + 1L)
            next = next.add(
                Tombstone(
                    kind = TombstoneKind.BOOK,
                    key = mergeKey,
                    deletedAt = deletedAt,
                    device = device,
                    label = existing?.label.orEmpty(),
                ),
            )
        }
        return next
    }

    /**
     * 把「这条删除会让本机丢进度」的墓碑摘掉，并收集要报给用户的冲突。
     *
     * 必须在**每一次** merge 之后调用：只摘本地那一次，云端墓碑一合并就又回来了。
     */
    fun absorbGuard(set: TombstoneSet): TombstoneSet {
        val plan = DeletionProgressGuard.evaluate(rawLocal.books, set, decisions)
        if (plan.conflicts.isNotEmpty()) {
            val known = deletionConflicts.mapTo(HashSet()) { it.key }
            deletionConflicts = deletionConflicts + plan.conflicts.filterNot { it.key in known }
        }
        // 两段评估可能检出同一批书，取最大值而不是累加
        autoRestored = maxOf(autoRestored, plan.resolvedRestored)
        // L2-5：撤销同样是「事实」，必须带时间翻成恢复记录，否则云端那份删除会把书再删一次
        var next = set.restoreBooks(plan.restored, at = now, device = device)
        // 用户确认删除、而书还在本地的情况：本轮裁剪会把它删掉，这里先把墓碑立起来
        for (hit in plan.confirmedDeleted) {
            next = next.add(
                TombstoneRules.bookTombstone(
                    book = hit.book,
                    // 沿用云端那个删除时间，不要用 now：否则用户之后把书加回来，
                    // addedAt 只要比 now 早就又会被这条墓碑压住
                    deletedAt = hit.tombstone.deletedAt,
                    device = device,
                ),
            )
        }
        return absorbSourceRestores(applyConfirmedDeletions(next))
    }
}
