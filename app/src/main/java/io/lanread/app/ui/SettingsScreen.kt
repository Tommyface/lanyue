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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(nav: NavController) {
    val context = LocalContext.current
    val app = context.applicationContext as android.app.Application
    val vm: SettingsViewModel = viewModel(factory = viewModelFactory {
        initializer { SettingsViewModel(app) }
    })
    val scope = rememberCoroutineScope()

    val url = remember { mutableStateOf(Prefs.webdavUrl(context)) }
    val user = remember { mutableStateOf(Prefs.webdavUser(context)) }
    val pass = remember { mutableStateOf(Prefs.webdavPass(context)) }
    var crashLogOpen by remember { mutableStateOf(false) }
    var autoBackupOn by remember { mutableStateOf(SyncPrefs.autoBackupEnabled(context)) }
    var autoBackupHours by remember { mutableStateOf(SyncPrefs.autoBackupIntervalHours(context)) }
    var cacheAhead by remember { mutableStateOf(SyncPrefs.autoCacheAhead(context)) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        uri?.let { u ->
            scope.launch {
                try {
                    val json = vm.exportText()
                    context.contentResolver.openOutputStream(u)
                        ?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    vm.message = "已导出 JSON 备份文件"
                } catch (e: Exception) {
                    vm.message = "导出失败：${e.message}"
                }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { u ->
            val text = runCatching {
                context.contentResolver.openInputStream(u)
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()
            if (text.isNullOrBlank()) {
                vm.message = "读取文件失败（需为 UTF-8 的 JSON 文本）"
            } else {
                vm.importText(text)
            }
        }
    }

    // 第六批：自定义字体——SAF 选择 .ttf/.otf，校验魔数后复制到 filesDir/fonts
    var fontPath by remember { mutableStateOf(Prefs.readerFontPath(context)) }
    val fontLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { u ->
            val bytes = runCatching {
                context.contentResolver.openInputStream(u)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null) {
                vm.message = "读取字体文件失败"
            } else if (io.lanread.app.ui.ReaderFont.importFromBytes(context, bytes)) {
                Prefs.setReaderFontPath(context, io.lanread.app.ui.ReaderFont.importedFile(context).absolutePath)
                fontPath = io.lanread.app.ui.ReaderFont.importedFile(context).absolutePath
                vm.message = "自定义字体已导入，阅读页与书架标题即刻生效"
            } else {
                vm.message = "字体文件无效（需为 .ttf/.otf 等字体格式）"
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "设置",
                        fontFamily = LanType.Display,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text("WebDAV 同步", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "填写服务器上一个专用目录的 URL（如 https://dav.example.com/lanread/）。云端按「清单 + 数据分片」增量同步：只传改动过的分片，两端都改过的书会逐条询问怎么合并。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = url.value,
                onValueChange = { url.value = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("服务器目录 URL") },
                singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = user.value,
                onValueChange = { user.value = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("用户名") },
                singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = pass.value,
                onValueChange = { pass.value = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("密码 / 应用密码") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation()
            )
            Spacer(Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = { vm.saveDav(url.value, user.value, pass.value) }) {
                    Text("保存配置")
                }
                OutlinedButton(
                    onClick = { vm.testDav(url.value, user.value, pass.value) },
                    enabled = !vm.busy
                ) { Text(if (vm.busy) "处理中…" else "测试连接") }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 预检判定目录属于别的应用时禁用同步：这一轮必然会中止，让用户先换目录更省事
                Button(
                    onClick = { vm.syncNow() },
                    enabled = !vm.busy && vm.preflight?.blocking != true
                ) { Text(if (vm.busy) "同步中…" else "立即同步") }
                OutlinedButton(onClick = { nav.navigate(Routes.SYNC_HISTORY) }) {
                    Text("同步历史")
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { vm.mergeLegacyNow() },
                enabled = !vm.busy
            ) { Text("并入旧版整库备份") }

            // L1-3：预检结论
            vm.preflight?.let { report ->
                Spacer(Modifier.height(10.dp))
                PreflightBanner(
                    report = report,
                    onUseSuggested = {
                        url.value = report.suggestedUrl
                        vm.saveDav(report.suggestedUrl, user.value, pass.value)
                    },
                    onDismiss = { vm.dismissPreflight() }
                )
            }
            // L1-4：最近一次同步结果（含冲突入口）
            vm.lastResult?.let { view ->
                Spacer(Modifier.height(10.dp))
                SyncResultCard(
                    view = view,
                    onOpenConflicts = if (view.syncId.isBlank()) null else {
                        { nav.navigate(Routes.syncConflicts(view.syncId)) }
                    }
                )
            }

            Spacer(Modifier.height(20.dp))
            Text("本地备份", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "导出书架、书源、阅读进度为 JSON 文件；导入为覆盖式（清空后写入）。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { exportLauncher.launch("lanread-backup.json") }) {
                    Text("导出 JSON 文件")
                }
                OutlinedButton(onClick = {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                }) { Text("导入 JSON 文件") }
            }

            Spacer(Modifier.height(20.dp))
            Text("替换净化", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "导入 legado 替换规则，阅读时链式净化章节内容。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { nav.navigate(Routes.REPLACE_RULES) }) {
                Text("管理替换规则")
            }

            Spacer(Modifier.height(20.dp))
            Text("定时同步与自动缓存", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "定时 WebDAV 备份在后台按所选间隔执行（需已配置 WebDAV 且网络可用）；自动缓存在阅读时预取后续章节并落盘，批量「缓存」会对选中书籍执行同一计划。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Switch(
                    checked = autoBackupOn,
                    onCheckedChange = {
                        autoBackupOn = it
                        SyncPrefs.setAutoBackupEnabled(context, it)
                        io.lanread.app.sync.SyncScheduler.applyBackupSchedule(context)
                        vm.message = if (it) "定时备份已开启（间隔 ${autoBackupHours} 小时）" else "定时备份已关闭"
                    }
                )
                Spacer(Modifier.width(8.dp))
                Text("定时 WebDAV 备份", fontSize = 13.sp)
            }
            if (autoBackupOn) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SyncPrefs.BACKUP_INTERVAL_CHOICES.forEach { h ->
                        IntervalChip(
                            label = "${h}h",
                            selected = autoBackupHours == h,
                            onClick = {
                                autoBackupHours = h
                                SyncPrefs.setAutoBackupIntervalHours(context, h)
                                io.lanread.app.sync.SyncScheduler.applyBackupSchedule(context)
                            }
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("自动缓存后续", fontSize = 13.sp)
                Slider(
                    value = cacheAhead.toFloat(),
                    onValueChange = {
                        cacheAhead = it.toInt()
                        SyncPrefs.setAutoCacheAhead(context, it.toInt())
                    },
                    valueRange = io.lanread.app.shelf.MIN_CACHE_AHEAD.toFloat()..
                        io.lanread.app.shelf.MAX_CACHE_AHEAD.toFloat(),
                    steps = io.lanread.app.shelf.MAX_CACHE_AHEAD - io.lanread.app.shelf.MIN_CACHE_AHEAD - 1,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text("${cacheAhead} 章", fontSize = 13.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "提示：若后台备份不生效，可在系统设置中允许本应用「忽略电池优化 / 自启动」，避免 Doze 休眠期间任务被延迟。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(20.dp))
            // 第六批：自定义字体 + 音量键翻页
            Text("阅读体验", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "选择 .ttf/.otf 字体文件，阅读正文与书架标题使用该字体；字体无效时回退系统默认。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    fontLauncher.launch(arrayOf("font/ttf", "font/otf", "font/*", "application/x-font-ttf", "application/x-font-opentype", "application/octet-stream"))
                }) { Text("选择字体文件") }
                if (fontPath.isNotBlank()) {
                    OutlinedButton(onClick = {
                        Prefs.setReaderFontPath(context, "")
                        fontPath = ""
                        vm.message = "已恢复系统默认字体"
                    }) { Text("恢复默认") }
                }
            }
            if (fontPath.isNotBlank()) {
                Text(
                    fontPath.substringAfterLast('/'),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("音量键翻页（音量下=下一页、音量上=上一页）", fontSize = 13.sp)
                Spacer(Modifier.width(8.dp))
                var volumeKeyOn by remember { mutableStateOf(Prefs.volumeKeyPage(context)) }
                Switch(
                    checked = volumeKeyOn,
                    onCheckedChange = {
                        volumeKeyOn = it
                        Prefs.setVolumeKeyPage(context, it)
                    }
                )
            }

            Spacer(Modifier.height(20.dp))
            Text("TTS 朗读", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "选择系统语音引擎与语速；引擎改动会在下次开始朗读时生效。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            var ttsEngines by remember { mutableStateOf<List<android.speech.tts.TextToSpeech.EngineInfo>>(emptyList()) }
            var selectedEngine by remember { mutableStateOf(Prefs.ttsEngine(context)) }
            var ttsRate by remember { mutableStateOf(Prefs.ttsRate(context)) }
            DisposableEffect(Unit) {
                var probe: android.speech.tts.TextToSpeech? = null
                probe = android.speech.tts.TextToSpeech(context) { st ->
                    if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                        ttsEngines = probe?.engines ?: emptyList()
                    }
                }
                onDispose { probe?.shutdown() }
            }
            // 系统默认引擎（空包名）+ 已安装引擎列表
            EngineRow("系统默认", "", selectedEngine) { picked ->
                selectedEngine = picked
                Prefs.setTtsEngine(context, picked)
            }
            ttsEngines.forEach { info ->
                EngineRow(info.label.ifBlank { info.name }, info.name, selectedEngine) { picked ->
                    selectedEngine = picked
                    Prefs.setTtsEngine(context, picked)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("语速", fontSize = 13.sp)
                Slider(
                    value = ttsRate,
                    onValueChange = {
                        ttsRate = it
                        Prefs.setTtsRate(context, it)
                    },
                    valueRange = 0.5f..3f,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(String.format("%.1f", ttsRate), fontSize = 13.sp)
            }

            Spacer(Modifier.height(20.dp))
            Text("诊断", fontSize = 16.sp, fontFamily = LanType.Display, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "应用闪退会自动记录堆栈（保留最近 5 份）；反馈问题时点开截图即可定位。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    crashLogOpen = true
                }) { Text("查看最近崩溃日志") }
            }

            Spacer(Modifier.height(20.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text("说明", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "· 云端同步是增量合并，不会清空本地书架；只有「并入旧版整库备份」会以整库为单位合并一次\n· 本地「导入 JSON」仍是覆盖式操作，会清空当前书架与书源后写入\n· WebDAV 密码以明文保存在应用私有目录（data/data/io.lanread.app），不外传任何其他服务器\n· 同步不含本地 TXT 文件本体，换设备后需自行拷贝原 TXT 文件",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 18.sp
                    )
                }
            }

            vm.message?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    it,
                    fontSize = 13.sp,
                    color = if (it.contains("失败") || it.contains("无效") || it.contains("错误"))
                        MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (crashLogOpen) {
        val log = remember { LanApp.latestCrashLog(context) }
        AlertDialog(
            onDismissRequest = { crashLogOpen = false },
            title = { Text("最近崩溃日志") },
            text = {
                if (log.isNullOrBlank()) {
                    Text("暂无崩溃记录。")
                } else {
                    Text(
                        log.take(6000),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 15.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (!log.isNullOrBlank()) {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("crash", log.take(20000))
                        )
                    }
                    crashLogOpen = false
                }) { Text(if (log.isNullOrBlank()) "关闭" else "复制并关闭") }
            }
        )
    }
}
