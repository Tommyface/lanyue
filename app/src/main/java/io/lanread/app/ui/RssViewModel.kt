package io.lanread.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import io.lanread.app.data.Prefs
import io.lanread.app.source.LanJs
import io.lanread.app.source.RssRepository
import io.lanread.app.source.RssSourceParser
import io.lanread.app.source.SourceRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch


class RssViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    val repo = RssRepository(db, app, SourceRepository(db, app))

    init {
        LanJs.ensure(app)
    }

    val sources = repo.sourcesFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    var activeSourceId by mutableStateOf<Long?>(null)
        private set
    var groupIndex by mutableStateOf(0)
        private set
    var page by mutableStateOf(1)
        private set
    var articles by mutableStateOf<List<RssRepository.Article>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    /** v0.4.67：下拉刷新中（与首次加载区分，避免整页 spinner 替换列表） */
    var refreshing by mutableStateOf(false)
        private set
    /** v0.4.67：本次列表来自 cacheFirst 本地快照 */
    var fromCache by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    // v0.4.66（T-26）：ruleNextPage 解析出的下一页 URL；空 = 由页码兜底
    var nextPageUrl by mutableStateOf<String?>(null)
        private set
    // 已加载页的实际 URL 栈，供 URL 翻页时回退上一页
    private val pageUrls = mutableListOf<String>()
    /** 当前源声明了未支持能力（cacheFirst 等）时的提示文案 */
    var unsupportedNotes by mutableStateOf<List<String>>(emptyList())
        private set

    private fun refreshSourceMeta(id: Long?) {
        val se = id?.let { sid -> sources.value?.firstOrNull { it.id == sid } }
        val src = se?.let { RssSourceParser.parseSingle(it.json) }
        unsupportedNotes = src?.unsupportedCapabilities() ?: emptyList()
    }

    var importMessage by mutableStateOf<String?>(null)
        private set
    var importing by mutableStateOf(false)

    /** v0.4.20：该订阅源是否视频类（带 ruleContent 自绘播放器） */
    fun isVideoSource(id: Long): Boolean {
        val list = sources.value ?: return false
        val se = list.firstOrNull { it.id == id } ?: return false
        return RssSourceParser.parseSingle(se.json)?.ruleContent?.isNotBlank() == true
    }

    // ---------- 源变量（与书源共享 LanJs 全局桥） ----------
    var vars by mutableStateOf<Map<String, String?>>(emptyMap())
        private set

    fun refreshVars() {
        vars = LanJs.java.all()
    }

    fun putVar(k: String, v: String) {
        LanJs.java.put(k, v)
        refreshVars()
    }

    fun removeVar(k: String) {
        LanJs.java.remove(k)
        refreshVars()
    }

    /** 订阅源搜索关键词（source.getVariable() 读的就是这个） */
    fun setSourceVariable(v: String) {
        LanJs.source.setVariable(v)
        refreshVars()
    }

    fun sourceVariable(): String = LanJs.source.getVariable()

    fun selectSource(id: Long?) {
        activeSourceId = id
        Prefs.setRssDefaultSourceId(getApplication(), id ?: 0)
        groupIndex = 0
        page = 1
        articles = emptyList()
        searchMode = false
        nextPageUrl = null
        pageUrls.clear()
        refreshSourceMeta(id)
        if (id != null) load()
    }

    fun selectGroup(i: Int) {
        groupIndex = i
        page = 1
        searchMode = false
        nextPageUrl = null
        pageUrls.clear()
        if (activeSourceId != null) load()
    }

    fun turnPage(delta: Int) {
        val next = page + delta
        if (next < 1) return
        if (searchMode) {
            page = next
            searchAgain()
            return
        }
        if (delta < 0) {
            page = next
            // 有 URL 栈时按真实 URL 回退，避免 {{page}} 模板与 URL 翻页混用跳页
            if (pageUrls.size >= 2) {
                pageUrls.removeAt(pageUrls.lastIndex)
                load(pageUrls.last())
            } else {
                load(null)
            }
            return
        }
        page = next
        val forward = nextPageUrl
        nextPageUrl = null
        load(forward)
    }

    // ---------- v0.4.21 订阅源搜索 ----------
    var searchMode by mutableStateOf(false)
        private set
    var searching by mutableStateOf(false)
        private set
    var searchKeyword by mutableStateOf("")
        private set

    fun search(keyword: String) {
        if (keyword.isBlank()) return
        searchKeyword = keyword
        page = 1
        searchMode = true
        nextPageUrl = null
        pageUrls.clear()
        searchAgain()
    }

    /** 退出搜索模式，回到分组浏览 */
    fun exitSearch() {
        searchMode = false
        page = 1
        nextPageUrl = null
        pageUrls.clear()
        if (activeSourceId != null) load()
    }

    private fun searchAgain() {
        val sid = activeSourceId ?: return
        viewModelScope.launch {
            searching = true
            message = null
            articles = emptyList()
            val list = repo.searchSource(sid, searchKeyword, page)
            searching = false
            if (list == null) {
                message = "该源不支持搜索（未配置 searchUrl）"
            } else {
                articles = list
                if (list.isEmpty()) {
                    val reason = repo.lastEmptyReason
                    message = if (reason != null) "没有搜到：$reason" else "没有搜到相关内容（或已到末页）"
                }
            }
        }
    }

    /** v0.4.67：下拉刷新——回到第 1 页并强制走网络，成功后覆盖快照 */
    fun refresh() {
        if (activeSourceId == null) return
        if (searchMode) {
            page = 1
            searchAgain()
            return
        }
        page = 1
        nextPageUrl = null
        pageUrls.clear()
        load(null, forceRefresh = true)
    }

    private fun load(urlOverride: String? = null, forceRefresh: Boolean = false) {
        val sid = activeSourceId ?: return
        viewModelScope.launch {
            loading = true
            refreshing = forceRefresh
            message = null
            // v0.4.66（T-26）：ruleNextPage 命中时按真实下一页 URL 请求，否则走模板页码
            val result = if (urlOverride != null) {
                repo.loadPageByUrl(sid, groupIndex, urlOverride, page, forceRefresh)
            } else {
                repo.loadGroupPage(sid, groupIndex, page, forceRefresh)
            }
            val list = result.articles
            articles = list
            fromCache = result.fromCache
            nextPageUrl = result.nextPageUrl
            if (result.pageUrl.isNotBlank()) {
                // 回退到已访问过的页时先截断，避免栈内重复
                while (pageUrls.size > 1 && pageUrls.contains(result.pageUrl) &&
                    pageUrls.last() != result.pageUrl) {
                    pageUrls.removeAt(pageUrls.lastIndex)
                }
                if (pageUrls.lastOrNull() != result.pageUrl) pageUrls.add(result.pageUrl)
            }
            loading = false
            refreshing = false
            if (list.isEmpty()) {
                val reason = repo.lastEmptyReason
                message = if (reason != null) "本页没有文章：$reason"
                else "本页没有文章（分组规则不适用、站点不可达或已到末页）"
            }
        }
    }

    fun import(text: String) {
        if (text.isBlank()) return
        importing = true
        viewModelScope.launch {
            val r = repo.import(text)
            importMessage = r.summary
            importing = false
        }
    }

    fun clearImportMessage() { importMessage = null }

    fun delete(id: Long) {
        viewModelScope.launch {
            repo.deleteSource(id)
            if (activeSourceId == id) {
                activeSourceId = null
                articles = emptyList()
                searchMode = false
                page = 1
            }
        }
    }
}
