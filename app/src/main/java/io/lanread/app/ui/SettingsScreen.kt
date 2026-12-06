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

class SettingsViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val backup = BackupRepository(AppDatabase.get(app))

    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)

    /**
     * L1-4：最近一次同步结果。
     *
     * 进页面先读一遍落盘存根（[SyncConflictStore.latest]）而不是只留内存：
     * 用户点完「立即同步」就把应用划掉、下次再进来，「上次同步推了几个分片」应当还在，
     * 否则这个结果卡只在当次会话有效，等于没做。
     */
    var lastResult by mutableStateOf<SyncResultView?>(null)

    /** L1-3：保存配置 / 测试连接后的根目录预检结论；用户点「知道了」清空。 */
    var preflight by mutableStateOf<PreflightReport?>(null)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            lastResult = SyncConflictStore.latest(getApplication<android.app.Application>())
                ?.let { SyncResultPresenter.from(it) }
        }
    }

    /** 保存配置：先落 Prefs，再预检（预检读的是 Prefs，所以顺序不能反）。 */
    fun saveDav(url: String, user: String, pass: String) {
        val a = getApplication<android.app.Application>()
        Prefs.setWebdavUrl(a, url.trim())
        Prefs.setWebdavUser(a, user.trim())
        Prefs.setWebdavPass(a, pass)
        message = "WebDAV 配置已保存（本地明文存储，仅保存在应用私有目录）"
        launchIo { preflight = IncrementalBackupSyncer.preflight(a) }
    }

    /** 测试连接：连通性 + 预检一起做，用户点一次就知道「能不能用、要不要换目录」。 */
    fun testDav(url: String, user: String, pass: String) {
        val a = getApplication<android.app.Application>()
        Prefs.setWebdavUrl(a, url.trim())
        Prefs.setWebdavUser(a, user.trim())
        Prefs.setWebdavPass(a, pass)
        launchIo {
            message = IncrementalBackupSyncer.test(url.trim(), user.trim(), pass)
                ?: "连接与鉴权通过（404 = 还没有备份文件，属正常）"
            preflight = IncrementalBackupSyncer.preflight(a)
        }
    }

    /**
     * 立即同步。
     *
     * 不复用 [launchIo]：同步失败要落成结果卡（红色的那张），而不是页脚一行小字 ——
     * 失败原因（鉴权、格式、冲突中止）都是用户下一步动作的依据，值得占一块版面。
     */
    fun syncNow() {
        if (busy) return
        busy = true
        message = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val record = IncrementalBackupSyncer.syncAndRecord(
                    getApplication<android.app.Application>()
                )
                lastResult = SyncResultPresenter.from(record)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastResult = SyncResultPresenter.failure(e.message ?: e::class.java.simpleName)
            } finally {
                busy = false
            }
        }
    }

    /** 并入旧版（单文件时代）备份：只在从老版本升级上来、云端还留着整库 JSON 时用得上。 */
    fun mergeLegacyNow() = launchIo {
        message = IncrementalBackupSyncer.mergeLegacy(getApplication<android.app.Application>())
    }

    fun dismissPreflight() {
        preflight = null
    }

    suspend fun exportText(): String = backup.exportText()

    fun importText(text: String) = launchIo {
        val (books, sources) = backup.importText(text)
        message = "导入成功：书架 $books 本、书源 $sources 条（覆盖原数据）"
    }

    private fun launchIo(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                message = "失败：${e.message}"
            }
            busy = false
        }
    }
}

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

@Composable
private fun EngineRow(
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
private fun IntervalChip(label: String, selected: Boolean, onClick: () -> Unit) {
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
private fun PreflightBanner(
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
