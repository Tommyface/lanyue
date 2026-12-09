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
