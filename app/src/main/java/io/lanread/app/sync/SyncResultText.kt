package io.lanread.app.sync

/**
 * 同步结果文案与统计的纯计算部分。
 *
 * 从 [IncrementalSyncEngine] 原样搬出：不改口径、不改文案，只是把「怎么说」和「怎么算」
 * 从「多久跑一次同步」里挪开。
 */

/**
 * 结果文案里补一句删除裁决的处置情况。
 *
 * 有意把「保留」和「待确认」分开说：前者是本机主动没删，后者是还需要用户点头 ——
 * 混成一句「N 项删除」会让用户以为书已经没了。
 */
internal fun StringBuilder.appendDeletionSettlement(
    pending: Int,
    restored: Int,
    sources: Int = 0,
) {
    if (restored > 0) append("，按上次选择保留 $restored 本仍在读的书")
    if (sources > 0) append("，本机重新加回的 $sources 个书源已撤销删除记录")
    if (pending > 0) append("，$pending 条删除与本机进度冲突待确认")
}

/** 删除冲突同样进 [MergeStats]，交给结果页与冲突页统一展示。 */
internal fun deletionStats(conflicts: List<SyncConflict>): MergeStats =
    if (conflicts.isEmpty()) {
        MergeStats()
    } else {
        MergeStats(
            conflicts = conflicts.map { it.summary },
            conflictDetails = conflicts,
        )
    }
