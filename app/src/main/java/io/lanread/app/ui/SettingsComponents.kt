package io.lanread.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavController
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.Prefs
import io.lanread.app.data.SyncPrefs
import io.lanread.app.LanApp
import io.lanread.app.source.BackupRepository
import io.lanread.app.sync.IncrementalBackupSyncer
import io.lanread.app.sync.PreflightLevel
import io.lanread.app.sync.PreflightReport
import io.lanread.app.sync.SyncConflictStore
import io.lanread.app.sync.SyncResultPresenter
import io.lanread.app.sync.SyncResultView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
fun EngineRow(
    label: String,
    pkg: String,
    selected: String,
    onPick: (String) -> Unit
) {
    Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onPick(pkg) }
            .padding(vertical = 6.dp)
    ) {
        androidx.compose.material3.RadioButton(
            selected = selected == pkg,
            onClick = { onPick(pkg) }
        )
        Text(label, fontSize = 13.sp)
    }
}

@Composable
fun IntervalChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(label, fontSize = 13.sp)
    }
}

/**
 * L1-3：根目录预检结论条。
 *
 * 三种情况文案要分开，因为用户能做的动作不同：
 * - 目录里有别的应用的文件（[PreflightReport.shouldSuggestSubdir]）→ 给一条「改用建议目录」的出路；
 * - 目录里是别人的澜阅清单（[PreflightReport.blocking]）→ 必须换目录，同步按钮同时被禁用；
 * - 空目录 / 澜阅自己的目录 → 只是告知，一个「知道了」就行，不要给多余按钮。
 */
@Composable
fun PreflightBanner(
    report: PreflightReport,
    onUseSuggested: () -> Unit,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (report.blocking) scheme.errorContainer else scheme.surfaceVariant
    val title = when {
        report.blocking -> "这个目录不能用作同步目录"
        report.shouldSuggestSubdir -> "建议换一个专用子目录"
        report.level == PreflightLevel.EMPTY -> "目录是空的，可以开始同步"
        else -> "目录检查通过"
    }
    val body = report.message.ifBlank {
        when (report.level) {
            PreflightLevel.FOREIGN_LAYOUT -> "云端已有一份属于其他应用/账号的清单，同步会互相覆盖。"
            PreflightLevel.FOREIGN_FILES -> "目录里已有别的文件，建议用子目录隔离，避免和它们混在一起。"
            PreflightLevel.EMPTY -> "首次同步会把本地数据分片上传，之后的同步只传改动部分。"
            PreflightLevel.READY -> "目录里已是澜阅自己的分片数据，可以直接同步。"
            PreflightLevel.UNKNOWN -> "无法列出目录内容（服务端不支持 PROPFIND），同步仍可继续。"
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                title,
                fontSize = 14.sp,
                fontFamily = LanType.Display,
                fontWeight = FontWeight.Bold,
                color = if (report.blocking) scheme.onErrorContainer else scheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            Text(body, fontSize = 12.sp, color = scheme.onSurfaceVariant, lineHeight = 18.sp)
            if (report.entries.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "目录内容：" + report.entries.take(5).joinToString("、"),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurfaceVariant
                )
            }
            if (report.shouldSuggestSubdir || report.blocking) {
                Spacer(Modifier.height(6.dp))
                Text(
                    report.suggestedUrl,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onUseSuggested) { Text("改用建议目录") }
                    TextButton(onClick = onDismiss) {
                        Text(if (report.blocking) "保持当前目录" else "不用了")
                    }
                }
            } else {
                Row { TextButton(onClick = onDismiss) { Text("知道了") } }
            }
        }
    }
}
