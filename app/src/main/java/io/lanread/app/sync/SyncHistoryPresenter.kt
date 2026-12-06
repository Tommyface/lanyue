package io.lanread.app.sync

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 历史列表里的一行，已经排好版。
 *
 * 和 L1-4 的 [SyncResultView] 一样，这里把「哪句话该出现在哪个位置」从 Composable 里搬出来，
 * 目的只有一个：这些规则能用纯 JVM 单测锁住。时间文案、状态标签的优先级、
 * 失败条目怎么显示，都属于「改一行就可能悄悄退化」的地方。
 */
data class SyncHistoryRow(
    val syncId: String,
    /** 列表主时间，如「今天 14:32」「昨天 09:05」「12-03 21:40」。 */
    val timeLabel: String,
    /** 展开后显示的完整时间。 */
    val fullTime: String,
    /** 动作，如「已合并两端改动」「同步失败」。 */
    val actionLabel: String,
    /** 状态标签，如「需处理 1 条冲突」「已按你的选择处理 2 条」「本次 0 传输」。 */
    val statusLabel: String,
    /** 计数摘要，如「推送 3 · 拉取 1 · 云端共 42 个分片」。 */
    val subtitle: String,
    val counters: SyncCounters,
    val isFailure: Boolean,
    val hasConflicts: Boolean,
    /** 冲突详情是否还在本地（冲突副本只留 3 次，旧条目会变成 false）。 */
    val copiesAvailable: Boolean,
    /** 引擎原始说明或失败原因，展开时展示。 */
    val message: String,
)

/** 设置页「同步历史」入口那一行的摘要。 */
data class SyncHistorySummary(
    val total: Int = 0,
    /** 最近一次同步时间（含失败），没有记录时为 0。 */
    val lastAt: Long = 0L,
    /** 最近一次成功时间，没有成功过时为 0。 */
    val lastSuccessAt: Long = 0L,
    /** 最近 5 次里的失败次数，用来决定入口是否显示警示色。 */
    val recentFailures: Int = 0,
    /** 最近连续「0 传输」的次数 —— 这是增量同步是否真的生效最直观的证据。 */
    val zeroStreak: Int = 0,
) {
    val hasHistory: Boolean get() = total > 0
}

/**
 * 把 [SyncHistoryEntry] 翻译成列表行。
 *
 * 时间只依赖 `now` 入参，不读 `System.currentTimeMillis()`：
 * 一是单测能固定「今天/昨天」的边界，二是列表一次性算完所有行时不会出现
 * 「第 1 行按 23:59:59 算、第 2 行按 00:00:00 算」这种跨日不一致。
 */
object SyncHistoryPresenter {

    fun row(
        entry: SyncHistoryEntry,
        now: Long,
        copiesAvailable: Boolean,
    ): SyncHistoryRow {
        val counters = entry.counters
        val actionLabel = when {
            entry.failed -> "同步失败"
            else -> actionLabel(entry.actionName)
        }
        return SyncHistoryRow(
            syncId = entry.syncId,
            timeLabel = shortTime(entry.finishedAt, now),
            fullTime = fullTime(entry.finishedAt),
            actionLabel = actionLabel,
            statusLabel = statusLabel(entry, counters),
            subtitle = subtitle(entry, counters),
            counters = counters,
            isFailure = entry.failed,
            hasConflicts = counters.conflicts > 0,
            copiesAvailable = copiesAvailable,
            message = if (entry.failed) entry.errorMessage.ifBlank { entry.message } else entry.message,
        )
    }

    fun rows(
        entries: List<SyncHistoryEntry>,
        now: Long,
        copiesAvailable: (String) -> Boolean,
    ): List<SyncHistoryRow> = entries.map { row(it, now, copiesAvailable(it.syncId)) }

    fun summary(entries: List<SyncHistoryEntry>): SyncHistorySummary {
        if (entries.isEmpty()) return SyncHistorySummary()
        val ordered = entries.sortedByDescending { it.finishedAt }
        return SyncHistorySummary(
            total = ordered.size,
            lastAt = ordered.first().finishedAt,
            lastSuccessAt = ordered.firstOrNull { !it.failed }?.finishedAt ?: 0L,
            recentFailures = ordered.take(5).count { it.failed },
            zeroStreak = ordered.takeWhile { !it.failed && it.counters.isZeroTransfer }.size,
        )
    }

    /** 设置页入口的副标题；没有历史时返回一句空态说明而不是空白。 */
    fun summaryLine(summary: SyncHistorySummary, now: Long): String = when {
        !summary.hasHistory -> "还没有同步记录"
        summary.recentFailures > 0 -> "最近一次 ${shortTime(summary.lastAt, now)} · 最近 5 次有 ${summary.recentFailures} 次失败"
        summary.zeroStreak >= 3 -> "最近一次 ${shortTime(summary.lastAt, now)} · 已连续 ${summary.zeroStreak} 次 0 传输"
        else -> "最近一次 ${shortTime(summary.lastAt, now)} · 共 ${summary.total} 条记录"
    }

    private fun actionLabel(actionName: String): String = when (actionName) {
        SyncAction.CREATED.name -> "首次备份完成"
        SyncAction.UPLOADED.name -> "已推送本地改动"
        SyncAction.PULLED.name -> "已拉取云端改动"
        SyncAction.MERGED.name -> "已合并两端改动"
        SyncAction.NO_CHANGE.name -> "云端已是最新"
        else -> "同步完成"
    }

    /**
     * 状态标签的优先级：失败 > 待处理冲突 > 按选择处理 > 0 传输 > 有更新。
     *
     * 「待处理冲突」必须压过「按选择处理」：同一次同步里既可能有新冲突、
     * 也可能有吃旧裁决的分歧，用户首先要看到的是**还有几件事要他做**。
     */
    private fun statusLabel(entry: SyncHistoryEntry, counters: SyncCounters): String = when {
        entry.failed -> "没有同步成功"
        counters.conflicts > 0 -> "需处理 ${counters.conflicts} 条冲突"
        counters.resolved > 0 -> "已按你的选择处理 ${counters.resolved} 条"
        counters.isZeroTransfer -> "本次 0 传输"
        else -> "已更新 ${counters.transferred} 个分片"
    }

    private fun subtitle(entry: SyncHistoryEntry, counters: SyncCounters): String = buildString {
        append("推送 ${counters.pushed} · 拉取 ${counters.pulled}")
        // 「删除」只留给实体删除：分片消失是清理，书架少书才是用户理解的删除。
        if (counters.deleted > 0) append(" · 清理 ${counters.deleted} 个空分片")
        if (counters.deletedEntities > 0) append(" · 删除 ${counters.deletedEntities} 项")
        if (entry.failed) {
            append(" · 未产生改动")
            return@buildString
        }
        if (entry.totalFiles > 0) append(" · 云端共 ${entry.totalFiles} 个分片")
        if (entry.localApplied) append(" · 已应用到本地书架")
    }

    // ── 时间格式 ────────────────────────────────────────────────────────────
    //
    // 只做「今天 / 昨天 / 月-日」三档：历史列表里精确到秒没有意义，
    // 而「昨天」比「12-05」更容易让用户判断这条记录是不是他要找的那次。

    private fun shortTime(ts: Long, now: Long): String {
        val hm = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts))
        val today = dayStart(now)
        val day = dayStart(ts)
        return when {
            day == today -> "今天 $hm"
            day == today - DAY -> "昨天 $hm"
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ts))
        }
    }

    private fun fullTime(ts: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts))

    private fun dayStart(ts: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = ts
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private const val DAY = 24L * 60 * 60 * 1000
}
