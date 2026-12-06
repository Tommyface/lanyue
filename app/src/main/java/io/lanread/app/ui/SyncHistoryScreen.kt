package io.lanread.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import io.lanread.app.sync.IncrementalBackupSyncer
import io.lanread.app.sync.SyncHistoryEntry
import io.lanread.app.sync.SyncHistoryFiles
import io.lanread.app.sync.SyncHistoryPresenter
import io.lanread.app.sync.SyncHistoryRow
import io.lanread.app.sync.SyncHistoryStore
import kotlinx.coroutines.launch

/**
 * 一次进页面要读的全部数据。
 *
 * 为什么要打成快照：`copiesAvailable` 每行都要查一次冲突目录（`SyncConflictStore.byId` 读 index.json）。
 * 若这几次 IO 写在组合里，页面任何一个状态变化（转圈、banner 出现）都会重跑 20 次文件读取。
 * 所以在 [loadSnapshot] 里一次读完，组合期只按 `syncId` 查集合。
 */
private data class HistorySnapshot(
    val entries: List<SyncHistoryEntry>,
    val copies: Set<String>,
    val now: Long,
)

private fun loadSnapshot(context: android.content.Context): HistorySnapshot {
    val now = System.currentTimeMillis()
    val entries = SyncHistoryStore.list(context)
    // 只有带冲突的条目才需要查副本；其余行不必碰磁盘
    val copies = entries
        .filter { it.conflicts > 0 }
        .filter { SyncHistoryStore.copiesAvailable(context, it.syncId) }
        .map { it.syncId }
        .toSet()
    return HistorySnapshot(entries = entries, copies = copies, now = now)
}

/**
 * 同步历史（L2-2）。
 *
 * ## 为什么需要这一页
 *
 * 设置页只有一张「上次同步」卡，它回答不了用户最常问的两个问题：
 * 「我昨天到底同步上没有」和「为什么最近老是传文件」。这两个都是**趋势问题**，
 * 单次结果看不出来，必须把最近若干次摆在一起。
 *
 * ## 数据来源只有一处
 *
 * 列表只读 [SyncHistoryStore]：`syncAndRecord()` 每次成功后补写一条，
 * 失败也在同一处补写，所以「设置页同步」「后台 Worker」「冲突裁决后强制同步」
 * 三种入口的记录口径完全一致，不会出现「后台跑过但历史里没有」的情况。
 *
 * ## 与冲突详情的边界
 *
 * 历史保留 20 条，冲突副本只保留最近 3 次（L1-4 的存储策略，不为列表扩容）。
 * 因此老条目上的冲突是**不可点**的，明确写「详情已清理」，而不是给一个点了报错的箭头。
 *
 * @param nav 用于返回与跳转冲突页；冲突路由与 L1-4 的 `Routes.SYNC_CONFLICTS` 保持一致。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncHistoryScreen(nav: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var snapshot by remember { mutableStateOf(loadSnapshot(context)) }
    var busy by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<String?>(null) }
    var bannerIsError by remember { mutableStateOf(false) }

    // 行与摘要只在快照变化时重算，不在每次组合时重排
    val rows = remember(snapshot) {
        SyncHistoryPresenter.rows(snapshot.entries, snapshot.now) { it in snapshot.copies }
    }
    val summary = remember(snapshot) { SyncHistoryPresenter.summary(snapshot.entries) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "同步历史",
                        fontFamily = LanType.Display,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            banner = null
                            scope.launch {
                                try {
                                    val record = IncrementalBackupSyncer.syncAndRecord(context)
                                    banner = "已同步：" + record.message.ifBlank { "完成" }
                                    bannerIsError = false
                                } catch (e: Exception) {
                                    banner = "同步失败：" + (e.message ?: "原因未知")
                                    bannerIsError = true
                                } finally {
                                    busy = false
                                    snapshot = loadSnapshot(context)
                                }
                            }
                        },
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "立即同步")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Text(
                SyncHistoryPresenter.summaryLine(summary, snapshot.now),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            banner?.let { text ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            if (bannerIsError) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(
                        text,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = if (bannerIsError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
                Spacer(Modifier.height(10.dp))
            }

            if (rows.isEmpty()) {
                Column(Modifier.padding(top = 24.dp)) {
                    Text(
                        "还没有同步记录",
                        fontSize = 14.sp,
                        fontFamily = LanType.Display,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "配置好 WebDAV 后点右上角同步，这里会记下每一次结果。",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@Scaffold
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(rows, key = { it.syncId }) { row ->
                    HistoryItem(
                        row = row,
                        onOpenConflicts = {
                            // 与 L1-4 的 Routes.SYNC_CONFLICTS 路径保持一致
                            nav.navigate(Routes.syncConflicts(row.syncId))
                        },
                    )
                }
                item {
                    Text(
                        "只保留最近 ${SyncHistoryFiles.KEEP} 次同步；冲突两端记录保留最近 3 次。",
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryItem(
    row: SyncHistoryRow,
    onOpenConflicts: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var expanded by remember(row.syncId) { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (row.isFailure) {
                    Modifier.border(1.dp, scheme.error.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                } else {
                    Modifier
                },
            ),
        colors = CardDefaults.cardColors(containerColor = scheme.surface),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    row.timeLabel,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                StatusPill(row)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                row.actionLabel,
                fontSize = 14.sp,
                fontFamily = LanType.Display,
                fontWeight = FontWeight.Bold,
                color = if (row.isFailure) scheme.error else scheme.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                row.subtitle,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = scheme.onSurfaceVariant,
            )

            if (row.hasConflicts) {
                Spacer(Modifier.height(4.dp))
                if (row.copiesAvailable) {
                    TextButton(
                        onClick = onOpenConflicts,
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text("查看 ${row.counters.conflicts} 条冲突的两端记录 →", fontSize = 12.sp)
                    }
                } else {
                    Text(
                        "本次有 ${row.counters.conflicts} 条冲突，详情已清理（只保留最近 3 次）",
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                Text(
                    row.fullTime,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    row.message.ifBlank { "（这次同步没有额外说明）" },
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    color = scheme.onSurface,
                )
            }
        }
    }
}

/** 状态标签：颜色只表达「要不要人管」，不用来区分动作。 */
@Composable
private fun StatusPill(row: SyncHistoryRow) {
    val scheme = MaterialTheme.colorScheme
    val (bg, fg) = when {
        row.isFailure -> scheme.errorContainer to scheme.onErrorContainer
        row.hasConflicts -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        row.counters.resolved > 0 -> scheme.secondaryContainer to scheme.onSecondaryContainer
        row.counters.isZeroTransfer -> scheme.surfaceVariant to scheme.onSurfaceVariant
        else -> scheme.primaryContainer to scheme.onPrimaryContainer
    }
    Box(
        Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(row.statusLabel, fontSize = 10.sp, color = fg)
    }
}

/**
 * 设置页「同步历史」入口那一行。
 *
 * 单独抽出来是为了让设置页只加一行调用，不必把格式化逻辑再抄一遍。
 * `entries` 由调用方传入而不是在这里读盘：设置页本来就要读一次，重复读没有意义。
 */
@Composable
fun SyncHistoryEntryRow(
    entries: List<SyncHistoryEntry>,
    onClick: () -> Unit,
    now: Long = System.currentTimeMillis(),
) {
    val summary = SyncHistoryPresenter.summary(entries)
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Text(
            "同步历史",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (summary.recentFailures > 0) scheme.error else scheme.onSurface,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            SyncHistoryPresenter.summaryLine(summary, now),
            fontSize = 11.sp,
            color = scheme.onSurfaceVariant,
        )
    }
}
