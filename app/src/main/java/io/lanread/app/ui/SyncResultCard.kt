package io.lanread.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.lanread.app.sync.SyncResultView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 同步结果卡（L1-4）。
 *
 * 四种计数并排展示，而不是写一句「同步完成」：
 * 用户真正关心的是「我这次改了的东西传上去了吗」「别人设备改的拉下来了吗」，
 * 这两个问题对应到推送/拉取两个数字，比任何文案都直接。
 *
 * 视觉上沿用设置页既有的语言：标题用 [LanType.Display] 衬线，数字用 [LanType.Folio] 等宽，
 * 不引入新颜色 —— 冲突只在有冲突时才升到 tertiary（赭签），和书架书签是同一个强调色。
 */
@Composable
fun SyncResultCard(
    view: SyncResultView,
    modifier: Modifier = Modifier,
    onOpenConflicts: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (view.isFailure) scheme.errorContainer else scheme.surfaceVariant

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    view.headline,
                    fontSize = 15.sp,
                    fontFamily = LanType.Display,
                    fontWeight = FontWeight.Bold,
                    color = if (view.isFailure) scheme.onErrorContainer else scheme.onSurface,
                )
                Spacer(Modifier.width(8.dp))
                if (view.finishedAt > 0L) {
                    Text(
                        formatTime(view.finishedAt),
                        fontSize = 11.sp,
                        fontFamily = LanType.Folio,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (view.showCounters) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CountCell("推送", view.counters.pushed, Modifier.weight(1f))
                    CountCell("拉取", view.counters.pulled, Modifier.weight(1f))
                    CountCell("删除", view.counters.deleted, Modifier.weight(1f))
                    CountCell(
                        label = "冲突",
                        value = view.counters.conflicts,
                        modifier = Modifier.weight(1f),
                        accent = view.counters.conflicts > 0,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                view.detail,
                fontSize = 12.sp,
                color = if (view.isFailure) scheme.onErrorContainer else scheme.onSurfaceVariant,
                lineHeight = 17.sp,
            )

            val hint = view.conflictHint
            if (hint != null) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        // 白底 + 赭色描边：卡片本身就是米色，直接铺 tertiaryContainer 会看不出层次
                        .background(scheme.surface)
                        .border(1.dp, scheme.tertiary, RoundedCornerShape(8.dp))
                        .clickable(enabled = onOpenConflicts != null) { onOpenConflicts?.invoke() }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        hint,
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        color = scheme.tertiary,
                        lineHeight = 17.sp,
                    )
                    if (onOpenConflicts != null) {
                        Icon(
                            Icons.Filled.KeyboardArrowRight,
                            contentDescription = "查看冲突副本",
                            tint = scheme.tertiary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CountCell(
    label: String,
    value: Int,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            value.toString(),
            fontSize = 18.sp,
            fontFamily = LanType.Folio,
            fontWeight = FontWeight.Bold,
            color = when {
                accent -> scheme.tertiary
                value > 0 -> scheme.primary
                else -> scheme.onSurfaceVariant
            },
        )
        Text(
            label,
            fontSize = 11.sp,
            color = scheme.onSurfaceVariant,
        )
    }
}

/** 「今天 14:03」这种相对日期说法，避免用户看到一长串时间戳。 */
private fun formatTime(millis: Long): String {
    val now = System.currentTimeMillis()
    val format = if (isSameDay(now, millis)) "HH:mm" else "MM-dd HH:mm"
    return runCatching {
        SimpleDateFormat(format, Locale.getDefault()).format(Date(millis))
    }.getOrNull() ?: ""
}

private fun isSameDay(a: Long, b: Long): Boolean {
    val fmt = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
    return fmt.format(Date(a)) == fmt.format(Date(b))
}

/** 空态占位：让「还没同步过」也有一块固定高度，而不是整块消失。 */
@Composable
fun SyncResultPlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        Text(
            "还没有同步记录。点「立即同步」后会在这里显示推送 / 拉取 / 删除 / 冲突计数。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 17.sp,
        )
    }
}
