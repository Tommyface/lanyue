package io.lanread.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavController
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.source.LegadoReplaceRule
import io.lanread.app.source.ReplaceRuleParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReplaceRulesViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    private val dao = db.replaceRuleDao()

    val rules = dao.all()

    fun toggle(rule: ReplaceRuleEntity, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { dao.update(rule.copy(enabled = enabled)) }
    }

    fun delete(rule: ReplaceRuleEntity) {
        viewModelScope.launch(Dispatchers.IO) { dao.delete(rule.id) }
    }

    /** 上移/下移：交换相邻两条的 sortOrder */
    fun move(rule: ReplaceRuleEntity, up: Boolean, current: List<ReplaceRuleEntity>) {
        val idx = current.indexOfFirst { it.id == rule.id }
        val otherIdx = if (up) idx - 1 else idx + 1
        if (idx < 0 || otherIdx !in current.indices) return
        val other = current[otherIdx]
        viewModelScope.launch(Dispatchers.IO) {
            dao.update(rule.copy(sortOrder = other.sortOrder))
            dao.update(other.copy(sortOrder = rule.sortOrder))
        }
    }

    /** 导入 legado 格式 JSON（追加，按 name+pattern 去重），返回导入摘要 */
    suspend fun import(text: String): String = withContext(Dispatchers.IO) {
        val parsed = ReplaceRuleParser.parseText(text)
        if (parsed.isEmpty()) return@withContext "IMPORT_EMPTY"
        val existing = dao.allOrdered()
        val keys = existing.map { it.name to it.pattern }.toSet()
        var added = 0
        var skipped = 0
        var order = (existing.maxOfOrNull { it.sortOrder } ?: 0) + 1
        for (r in parsed) {
            if (r.pattern.isBlank()) { skipped++; continue }
            if ((r.name to r.pattern) in keys) { skipped++; continue }
            dao.insert(
                ReplaceRuleEntity(
                    name = r.name,
                    group = r.group ?: "",
                    pattern = r.pattern,
                    replacement = r.replacement,
                    scope = r.scope ?: "",
                    isRegex = r.effectiveIsRegex,
                    enabled = r.enabled ?: true,
                    sortOrder = order++
                )
            )
            added++
        }
        "ADDED:$added;SKIPPED:$skipped"
    }

    /** 导出为 legado 格式 JSON 数组 */
    suspend fun export(): String = withContext(Dispatchers.IO) {
        val all = dao.allOrdered()
        ReplaceRuleParser.export(
            all.map {
                LegadoReplaceRule(
                    name = it.name,
                    group = it.group,
                    pattern = it.pattern,
                    replacement = it.replacement,
                    scope = it.scope,
                    isRegex = it.isRegex,
                    enabled = it.enabled,
                    sortNumber = it.sortOrder
                )
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReplaceRulesScreen(nav: NavController) {
    val context = LocalContext.current
    val app = context.applicationContext as android.app.Application
    val vm: ReplaceRulesViewModel = viewModel(factory = viewModelFactory {
        initializer { ReplaceRulesViewModel(app) }
    })
    val scope = rememberCoroutineScope()
    val rules by vm.rules.collectAsState(initial = emptyList())
    var message by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        uri?.let { u ->
            scope.launch {
                try {
                    val json = vm.export()
                    context.contentResolver.openOutputStream(u)
                        ?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    message = "EXPORT_OK"
                } catch (e: Exception) {
                    message = "EXPORT_FAIL:${e.message}"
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
                message = "READ_FAIL"
            } else {
                scope.launch { message = vm.import(text) }
            }
        }
    }

    fun showMsg(raw: String): String = when {
        raw == "IMPORT_EMPTY" -> "未解析到替换规则（需 legado 格式 JSON 数组）"
        raw.startsWith("ADDED:") -> "导入成功：新增 " + raw.substringAfter("ADDED:").substringBefore(";") +
            " 条，跳过 " + raw.substringAfter("SKIPPED:") + " 条"
        raw == "EXPORT_OK" -> "已导出替换规则文件"
        raw.startsWith("EXPORT_FAIL") -> "导出失败：" + raw.substringAfter(":")
        raw == "READ_FAIL" -> "读取文件失败（需为 UTF-8 的 JSON 文本）"
        else -> raw
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text("替换净化", fontFamily = LanType.Display, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        val text = cm?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                        scope.launch { message = showMsg(vm.import(text)) }
                    }) { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "从剪贴板导入") }
                    IconButton(onClick = {
                        exportLauncher.launch("lanread-replace-rules.json")
                    }) { Icon(Icons.Filled.ArrowDownward, contentDescription = "导出文件") }
                    IconButton(onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                    }) { Icon(Icons.Filled.ArrowUpward, contentDescription = "导入文件") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(6.dp))
            Text(
                "规则在阅读时按顺序链式应用（先于正文净化）。scope 为空 = 全局；多值用 || 分隔，! 前缀排除。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            message?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(6.dp))
            if (rules.isEmpty()) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(
                        "还没有规则。可从剪贴板或文件导入 legado 替换规则 JSON。",
                        Modifier.padding(14.dp),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)
                ) {
                    items(rules, key = { it.id }) { rule ->
                        Card(Modifier.fillMaxWidth()) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(6.dp)) {
                                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                                    Text(
                                        (rule.name.ifBlank { rule.pattern.take(24) }) +
                                            if (rule.group.isNotBlank()) "  [" + rule.group + "]" else "",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        (if (rule.isRegex) "regex " else "text ") + rule.pattern.take(60) +
                                            " → " + rule.replacement.take(30),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(onClick = { vm.move(rule, true, rules) }) {
                                    Icon(Icons.Filled.ArrowUpward, contentDescription = "上移", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { vm.move(rule, false, rules) }) {
                                    Icon(Icons.Filled.ArrowDownward, contentDescription = "下移", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { vm.delete(rule) }) {
                                    Icon(Icons.Filled.Delete, contentDescription = "删除", modifier = Modifier.size(18.dp))
                                }
                                Checkbox(checked = rule.enabled, onCheckedChange = { vm.toggle(rule, it) })
                            }
                        }
                    }
                }
            }
        }
    }
}
