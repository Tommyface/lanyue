package io.lanread.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import io.lanread.app.sync.ConflictChoice
import io.lanread.app.sync.ConflictDecision
import io.lanread.app.sync.ConflictFingerprint
import io.lanread.app.sync.IncrementalBackupSyncer
import io.lanread.app.sync.SyncConflict
import io.lanread.app.sync.SyncConflictDecisionStore
import io.lanread.app.sync.SyncConflictKind
import io.lanread.app.sync.SyncConflictRecord
import io.lanread.app.sync.SyncConflictStore
import kotlinx.coroutines.launch

/**
 * 冲突页（L1-4 只读 → L2-1 可裁决）。
 *
 * ## 为什么不弹窗
 *
 * 冲突数量可能不止一条，且每条都带两段 JSON；塞进 AlertDialog 会变成一屏套一屏。
 * 单独一页可以「列表 → 展开某条 → 只看它」，返回键行为也符合直觉。
 *
 * ## 数据从哪来
 *
 * 只读 [SyncConflictStore] 落盘的 `index.json`：即使 App 被系统杀掉、
 * 通知被划掉，重新进来仍然能看到同一份记录（这也是不把结果只放内存的原因）。
 *
 * ## L2-1 的取舍：裁决后不把条目从列表里删掉
 *
 * 点完「保留本地」立刻刷新列表会让条目当场消失，用户来不及确认自己点的是哪一条、
 * 结果是什么。所以本轮**保留条目并打上「已保留本地」标记**，页首给一行结果；
 * 下次再进来（读的是新一轮记录）自然就没有这条了。
 *
 * @param syncId 具体某次同步；传空串或 `latest` 时展示最近一次。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncConflictScreen(nav: NavController, syncId: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var record by remember(syncId) { mutableStateOf(loadRecord(context, syncId)) }
    // 界面上要立刻反映「刚选过」，所以自己维护一份裁决视图，不等下次同步
    var decisions by remember(syncId) { mutableStateOf(SyncConflictDecisionStore.load(context)) }
    var busyKey by remember(syncId) { mutableStateOf<String?>(null) }
    var banner by remember(syncId) { mutableStateOf<String?>(null) }
    var bannerIsError by remember(syncId) { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "同步冲突",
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
            )
        },
    ) { padding ->
        val current = record
        if (current == null || current.conflicts.isEmpty()) {
            // 刚裁决完最后一条时 record 会被换成最新一轮记录（冲突列表为空）。
            // 这时必须把结果说出来，否则用户点完按钮只看到「没有冲突」，会以为没生效。
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 24.dp),
            ) {
                Text(
                    when {
                        bannerIsError -> "这次没有应用成功"
                        banner != null -> "冲突已处理"
                        current == null -> "没有找到冲突记录"
                        else -> "这次同步没有冲突"
                    },
                    fontSize = 14.sp,
                    fontFamily = LanType.Display,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    banner ?: if (current == null) {
                        "记录可能已被清理（只保留最近 3 次）。"
                    } else {
                        "两端内容一致，不需要人工选择。"
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 17.sp,
                )
            }
            return@Scaffold
        }

        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Text(
                "共 ${current.conflicts.size} 项，来自 ${formatStamp(current.finishedAt)} 的同步。" +
                    "冲突一律不静默覆盖：两项都保留，可以在这里选一边，也可以只看两端原始记录。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp,
            )

            banner?.let { text ->
                Spacer(Modifier.height(8.dp))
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
            }

            Spacer(Modifier.height(10.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(current.conflicts) { index, conflict ->
                    ConflictItem(
                        index = index,
                        record = current,
                        conflict = conflict,
                        decided = decisionFor(decisions, conflict),
                        busy = busyKey == conflict.key,
                        onChoose = { choice ->
                            busyKey = conflict.key
                            scope.launch {
                                try {
                                    val outcome = IncrementalBackupSyncer.resolveConflict(
                                        context = context,
                                        record = current,
                                        conflict = conflict,
                                        choice = choice,
                                    )
                                    decisions = SyncConflictDecisionStore.load(context)
                                    banner = buildString {
                                        append(outcome.message)
                                        val synced = outcome.record
                                        when {
                                            synced != null -> {
                                                append("；已同步：")
                                                append(synced.message.ifBlank { "完成" })
                                                if (synced.conflictCount > 0) {
                                                    append("（另有 ${synced.conflictCount} 项待处理）")
                                                }
                                            }
                                            outcome.syncError != null -> {
                                                append("；但同步失败：")
                                                append(outcome.syncError)
                                                append("。选择已记下，下次同步会自动生效")
                                            }
                                        }
                                    }
                                    bannerIsError = outcome.syncError != null
                                    // 有新记录就换上去：页首数字与「待处理」提示必须和真实结果一致
                                    outcome.record?.let { record = it }
                                } catch (e: Exception) {
                                    banner = e.message ?: "应用失败，请稍后重试"
                                    bannerIsError = true
                                } finally {
                                    busyKey = null
                                }
                            }
                        },
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun ConflictItem(
    index: Int,
    record: SyncConflictRecord,
    conflict: SyncConflict,
    decided: ConflictDecision?,
    busy: Boolean,
    onChoose: (ConflictChoice) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var expanded by remember(conflict.key, conflict.summary) { mutableStateOf(false) }
    // 删除冲突的「按云端删除」是不可逆的：书和进度一起没，且下一轮还会传播到别的设备。
    // 单独要点一次确认，别让它和「保留本地」一样一键生效。
    var confirmDelete by remember(conflict.key) { mutableStateOf(false) }
    // 展开时才读副本文件：列表页多数条目不会被展开，没必要在组合期做 IO
    val copyText: String? = remember(conflict.copyName, expanded) {
        if (expanded) SyncConflictStore.readCopy(context, record, conflict) else null
    }
    val copyPath = conflict.copyName?.let { "sync-conflicts/${record.syncId}/$it" }
    val canResolve = conflict.canResolve && decided == null && !busy

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = scheme.surface),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .background(scheme.tertiaryContainer, RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        "${index + 1} · ${conflict.kind.label}",
                        fontSize = 10.sp,
                        color = scheme.onTertiaryContainer,
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (expanded) "收起" else "查看两端记录",
                    fontSize = 11.sp,
                    color = scheme.primary,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                conflict.summary,
                fontSize = 13.sp,
                color = scheme.onSurface,
                lineHeight = 19.sp,
            )

            Spacer(Modifier.height(8.dp))
            when {
                // 已裁决：只留一个状态标签，不再给按钮 —— 再点一次只会把数据改回来
                decided != null -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .background(scheme.secondaryContainer, RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                "已${conflict.kind.decidedLabel(decided.choice)}",
                                fontSize = 11.sp,
                                color = scheme.onSecondaryContainer,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            formatStamp(decided.decidedAt),
                            fontSize = 10.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                // 旧记录没有稳定 key / 副本坏了：明说不能在这里解决，别给死按钮
                !conflict.canResolve -> {
                    Text(
                        "这条来自旧版本记录，无法在这里选择。重新同步一次后，新记录的冲突可以直接处理。",
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                        lineHeight = 16.sp,
                    )
                }
                else -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(onClick = { onChoose(ConflictChoice.KEEP_LOCAL) }, enabled = canResolve) {
                            Text(conflict.kind.localLabel(), fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                if (conflict.kind == SyncConflictKind.DELETE_PROGRESS) {
                                    confirmDelete = true
                                } else {
                                    onChoose(ConflictChoice.KEEP_REMOTE)
                                }
                            },
                            enabled = canResolve,
                        ) {
                            Text(conflict.kind.remoteLabel(), fontSize = 12.sp)
                        }
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                }
            }

            if (expanded) {
                Spacer(Modifier.height(10.dp))
                // 删除冲突的两侧不是「两个版本的同一个字段」，而是「书还在」和「书被删了」，
                // 沿用「本地版本 / 云端版本」会让人以为是在比字段值
                val deletion = conflict.kind == SyncConflictKind.DELETE_PROGRESS
                RecordBlock(if (deletion) "本机记录（仍在读）" else "本地版本", conflict.localRecord)
                Spacer(Modifier.height(8.dp))
                RecordBlock(if (deletion) "云端记录（已删除）" else "云端版本", conflict.remoteRecord)

                if (copyPath != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "副本文件：$copyPath",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            val text = copyText ?: buildString {
                                appendLine(conflict.summary)
                                appendLine()
                                appendLine("【本地】")
                                appendLine(conflict.localRecord ?: "（无）")
                                appendLine()
                                appendLine("【云端】")
                                appendLine(conflict.remoteRecord ?: "（无）")
                            }
                            clipboard.setText(AnnotatedString(text))
                        },
                    ) { Text("复制副本", fontSize = 12.sp) }
                }
            }
        }
    }

    // 只有删除冲突会走到这里：两个按钮一键生效没问题，但「删掉一本书」不是
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("确认按云端删除？", fontSize = 15.sp) },
            text = {
                Text(
                    "本机会移除这本书和它的阅读进度，删除还会继续同步到其它设备，之后无法恢复。" +
                        "如果你想继续读，选「保留这本书」就会保留进度。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onChoose(ConflictChoice.KEEP_REMOTE)
                    },
                ) { Text("删除", fontSize = 12.sp) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消", fontSize = 12.sp) }
            },
        )
    }
}

@Composable
private fun RecordBlock(title: String, text: String?) {
    val scheme = MaterialTheme.colorScheme
    Column {
        Text(
            title,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = scheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .background(scheme.surfaceVariant, RoundedCornerShape(8.dp))
                .padding(8.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text ?: "（未取到该侧原始记录）",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

private fun loadRecord(
    context: android.content.Context,
    syncId: String,
): SyncConflictRecord? = if (syncId.isBlank() || syncId == LATEST) {
    SyncConflictStore.latest(context)
} else {
    SyncConflictStore.byId(context, syncId) ?: SyncConflictStore.latest(context)
}

/**
 * 这一条当前是否有「仍然有效」的裁决。
 *
 * 必须比对指纹：同 key 但两端值已经变了，说明是新的分歧，
 * 标签要是还显示「已保留本地」就会骗人 —— 实际下一轮会再报一次冲突。
 */
private fun decisionFor(
    decisions: Map<String, ConflictDecision>,
    conflict: SyncConflict,
): ConflictDecision? {
    val decision = decisions[conflict.key] ?: return null
    // 算不出指纹（副本坏了、记录不完整）就当作没裁决：宁可让用户再点一次，也不能显示假状态
    val fingerprints = ConflictFingerprint.of(conflict) ?: return null
    return if (decision.matches(fingerprints.first, fingerprints.second)) decision else null
}

/** 供导航参数使用：`syncConflict/latest` 表示最近一次。 */
const val LATEST = "latest"

fun formatStamp(millis: Long): String = runCatching {
    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        .format(java.util.Date(millis))
}.getOrNull() ?: "未知时间"
