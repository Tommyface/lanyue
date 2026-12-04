package io.lanread.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.size
import io.lanread.app.R
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.SyncPrefs
import io.lanread.app.shelf.GroupInfo
import io.lanread.app.shelf.GroupRef
import io.lanread.app.shelf.ShelfItem
import io.lanread.app.shelf.ShelfViewMode
import io.lanread.app.shelf.UNGROUPED_ID
import io.lanread.app.shelf.BatchSelection
import io.lanread.app.shelf.applyBatchOp
import io.lanread.app.shelf.buildShelfItems
import io.lanread.app.shelf.booksForGroupView
import io.lanread.app.shelf.moveTargets
import io.lanread.app.reader.TxtCodec
import io.lanread.app.source.EpubParser
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShelfViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    private val bookDao = db.bookDao()
    private val groupDao = db.bookGroupDao()

    val books = bookDao.all()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val groups = groupDao.all()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ---------- 分组视图状态 ----------
    var viewMode by mutableStateOf(ShelfViewMode.ALL)
        private set
    var viewGroupId by mutableStateOf(UNGROUPED_ID)
        private set
    var collapsed by mutableStateOf(emptySet<Long>())
        private set

    fun collapsedSet(): Set<Long> = collapsed

    // ---------- 批量选择（状态机） ----------
    var selection by mutableStateOf(BatchSelection())
        private set

    fun selectionToggle(id: Long) { selection = selection.toggle(id) }
    fun selectionSelectAll(ids: List<Long>) { selection = selection.selectAll(ids) }
    fun selectionInvert(ids: List<Long>) { selection = selection.invert(ids) }
    fun selectionClear() { selection = selection.clear() }
    fun selectionRequestDelete() { selection = selection.requestDeleteConfirm() }
    fun selectionCancelDelete() { selection = selection.cancelDeleteConfirm() }

    fun toggleGroupCollapse(id: Long) {
        collapsed = if (id in collapsed) collapsed - id else collapsed + id
    }

    fun selectView(mode: ShelfViewMode, groupId: Long = UNGROUPED_ID) {
        viewMode = mode
        viewGroupId = groupId
        selection = selection.clear()
    }

    fun createGroup(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val maxSort = groups.value?.maxOfOrNull { it.sortOrder } ?: 0
            groupDao.insert(BookGroupEntity(name = name.trim(), sortOrder = maxSort + 1))
        }
    }

    fun renameGroup(id: Long, name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            groupDao.byId(id)?.let { groupDao.update(it.copy(name = name.trim())) }
        }
    }

    /** 删除分组：组内书归未分组 */
    fun deleteGroup(id: Long) {
        if (id == UNGROUPED_ID) return
        viewModelScope.launch {
            groupDao.clearGroupOf(id)
            groupDao.delete(id)
            if (viewMode == ShelfViewMode.GROUP && viewGroupId == id) {
                viewMode = ShelfViewMode.ALL
                viewGroupId = UNGROUPED_ID
            }
        }
    }

    fun createGroupAndMove(name: String, bookIds: Set<Long>) {
        if (name.isBlank() || bookIds.isEmpty()) return
        viewModelScope.launch {
            val gid = groupDao.insert(BookGroupEntity(name = name.trim()))
            bookDao.setGroup(bookIds.toList(), gid)
        }
    }

    fun moveBooks(ids: Set<Long>, targetGroupId: Long) {
        if (ids.isEmpty()) return
        viewModelScope.launch { bookDao.setGroup(ids.toList(), targetGroupId) }
    }

    fun deleteBooks(ids: Set<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            bookDao.deleteByIds(ids.toList())
            ids.forEach {
                db.bookChapterDao().deleteByBook(it)
                io.lanread.app.shelf.ChapterCacheStore.deleteBook(getApplication(), it)
            }
        }
    }

    fun enqueueBatchCache(ids: Set<Long>) {
        val app = getApplication<android.app.Application>()
        viewModelScope.launch {
            ids.forEach { id ->
                val b = bookDao.byId(id) ?: return@forEach
                if (b.type != 0) io.lanread.app.sync.SyncScheduler.enqueueBookCache(app, id)
            }
        }
    }

    fun importTxt(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    val name = uri.lastPathSegment?.substringBeforeLast('.') ?: "未命名"
                    if (name.endsWith(".epub", ignoreCase = true)) {
                        importEpub(uri, name.dropLast(5))
                        return@runCatching
                    }
                    val bytes = getApplication<android.app.Application>()
                        .contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching
                    val text = TxtCodec.decode(bytes)
                    bookDao.insert(
                        BookEntity(
                            title = name,
                            author = "本地导入",
                            type = 0,
                            uri = uri.toString(),
                            intro = "共 ${text.length} 字"
                        )
                    )
                }
            }
        }
    }

    /**
     * EPUB local import: normalize to a plain-text file in app storage so the
     * reader/progress pipeline treats it exactly like an imported local TXT book.
     */
    private suspend fun importEpub(uri: Uri, title: String) {
        val app = getApplication<android.app.Application>()
        val tmp = File.createTempFile("import_", ".epub", app.cacheDir)
        try {
            app.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it, 64 * 1024) }
            } ?: return
            val outFile = File(File(app.filesDir, "epub").apply { mkdirs() }, "$title-${System.currentTimeMillis()}.txt")
            val coverDir = File(app.filesDir, "covers").apply { mkdirs() }
            // Per-chapter staging: index rows reference standalone files (offsets = -1).
            val stageDir = File(app.cacheDir, "epub_chapters_${System.currentTimeMillis()}").apply { mkdirs() }
            val titles = ArrayList<Pair<Int, String>>()
            val result = EpubParser.parse(tmp, outFile, coverDir) { idx, chapterTitle, text ->
                File(stageDir, "$idx.txt").writeText(text)
                titles.add(idx to chapterTitle)
            }
            val bookId = bookDao.insert(
                BookEntity(
                    title = title.ifBlank { result.title.ifBlank { "EPUB" } },
                    author = result.author.ifBlank { "本地导入" },
                    type = 0,
                    uri = android.net.Uri.fromFile(outFile).toString(),
                    coverUrl = result.coverPath?.let { android.net.Uri.fromFile(File(it)).toString() } ?: "",
                    intro = "EPUB ${result.chapterCount} 章"
                )
            )
            // Move staged chapter files into the persistent chapter cache dir.
            val targetDir = io.lanread.app.shelf.ChapterCacheStore.dir(app, bookId)
            runCatching {
                if (!stageDir.renameTo(targetDir)) stageDir.copyRecursively(targetDir, overwrite = true)
            }
            stageDir.deleteRecursively()
            db.bookChapterDao().insertAll(
                titles.map { (idx, t) ->
                    io.lanread.app.data.BookChapterEntity(bookId, idx, t, -1, -1)
                }
            )
        } finally {
            tmp.delete()
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            bookDao.delete(id)
            db.bookChapterDao().deleteByBook(id)
            io.lanread.app.shelf.ChapterCacheStore.deleteBook(getApplication(), id)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ShelfScreen(nav: NavController) {
    val context = LocalContext.current
    val app = context.applicationContext as android.app.Application
    val vm: ShelfViewModel = viewModel(factory = viewModelFactory {
        initializer { ShelfViewModel(app) }
    })
    val books by vm.books.collectAsState()
    val groups by vm.groups.collectAsState()

    val pickTxt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            vm.importTxt(it)
        }
    }

    // ---------- 分组管理弹窗状态 ----------
    var editGroupId by remember { mutableStateOf<Long?>(null) }         // 重命名的分组
    var deleteGroupId by remember { mutableStateOf<Long?>(null) }       // 删除分组确认
    var showMoveDialog by remember { mutableStateOf(false) }
    var createOpen by remember { mutableStateOf(false) }

    val sel = vm.selection
    val inSelectMode = !sel.isEmpty || sel.deleteConfirmPending

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (inSelectMode) {
                        Text(
                            "已选 ${sel.count} 本",
                            fontFamily = LanType.Display,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp
                        )
                    } else {
                        Text(
                            "澜阅",
                            fontFamily = LanType.Display,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            letterSpacing = 2.sp
                        )
                    }
                },
                navigationIcon = {
                    if (inSelectMode) {
                        IconButton(onClick = { vm.selectionClear() }) {
                            Icon(Icons.Filled.Close, contentDescription = "退出多选")
                        }
                    }
                },
                actions = {
                    if (inSelectMode) {
                        IconButton(onClick = {
                            vm.selectionSelectAll(currentBookIds(books, groups, vm))
                        }) { Icon(Icons.Filled.CheckCircle, contentDescription = "全选") }
                        IconButton(onClick = {
                            vm.selectionInvert(currentBookIds(books, groups, vm))
                        }) { Icon(Icons.Filled.SwapVert, contentDescription = "反选") }
                    } else {
                        IconButton(onClick = { nav.navigate(Routes.SEARCH) }) {
                            Icon(Icons.Filled.Search, contentDescription = "搜索")
                        }
                        IconButton(onClick = { nav.navigate(Routes.EXPLORE) }) {
                            Icon(Icons.Filled.Menu, contentDescription = "发现")
                        }
                        IconButton(onClick = { nav.navigate(Routes.RSS) }) {
                            Icon(Icons.Filled.Notifications, contentDescription = "订阅")
                        }
                        IconButton(onClick = { nav.navigate(Routes.SOURCES) }) {
                            Icon(Icons.AutoMirrored.Filled.List, contentDescription = "书源")
                        }
                        IconButton(onClick = { nav.navigate(Routes.SETTINGS) }) {
                            Icon(Icons.Filled.Settings, contentDescription = "设置")
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (!inSelectMode) {
                FloatingActionButton(onClick = { pickTxt.launch(arrayOf("text/plain", "application/epub+zip", "application/octet-stream")) }) {
                    Icon(Icons.Filled.Add, contentDescription = "导入本地 TXT")
                }
            }
        }
    ) { padding ->
        val list = books
        if (list == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (list.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(padding).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // v0.4.23：空态插画（开卷小书浮于澜水）
                Icon(
                    painterResource(R.drawable.ic_shelf_empty),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(96.dp)
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    "书架还空着",
                    fontFamily = LanType.Display,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "点右下角 + 导入一本本地 TXT；\n或从书源找书，加入书架。\n首次使用，先到「书源」导入 Legado 书源。",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    lineHeight = 22.sp
                )
            }
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                // ---------- 分组条：全部 / 未分组 / 各分组（长按可重命名/删除） ----------
                if (!inSelectMode) {
                    GroupChipsRow(
                        groups = (groups ?: emptyList()).toGroupInfos(),
                        mode = vm.viewMode,
                        viewGroupId = vm.viewGroupId,
                        onSelect = { mode, gid ->
                            vm.selectView(mode, gid)
                        },
                        onEdit = { g ->
                            editGroupId = g.id
                        },
                        onCreate = { createOpen = true }
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val mode = vm.viewMode
                    if (mode == ShelfViewMode.ALL) {
                        // 分组折叠展示（无书分组不显示）
                        val g = (groups ?: emptyList()).toGroupInfos()
                        val pairs = list.map { it.id to it.groupId }
                        val items = buildShelfItems(pairs, g, ShelfViewMode.ALL, vm.collapsedSet())
                        items(items, key = { keyOf(it) }) { item ->
                            when (item) {
                                is ShelfItem.Header -> {
                                    val node = item.node
                                    GroupHeaderRow(
                                        name = node.group.name,
                                        count = node.bookCount,
                                        collapsed = node.collapsed,
                                        onClick = { vm.toggleGroupCollapse(node.group.id) },
                                        onLongClick = { deleteGroupId = node.group.id }
                                    )
                                }
                                is ShelfItem.Book -> {
                                    val book = list.firstOrNull { it.id == item.bookId } ?: return@items
                                    BookRowCard(
                                        book = book,
                                        selected = inSelectMode && book.id in vm.selection.selected,
                                        onClick = {
                                            if (inSelectMode) vm.selectionToggle(book.id)
                                            else nav.navigate(Routes.reader(book.id, book.chapterIndex, book.uri))
                                        },
                                        onLongClick = {
                                            if (!inSelectMode) vm.selectionToggle(book.id)
                                        }
                                    )
                                }
                            }
                        }
                    } else {
                        val gid = if (mode == ShelfViewMode.UNGROUPED) UNGROUPED_ID else vm.viewGroupId
                        val ids = booksForGroupView(
                            list.map { it.id to it.groupId },
                            (groups ?: emptyList()).toGroupInfos(), gid
                        ).toSet()
                        val shown = list.filter { it.id in ids }
                        items(shown, key = { it.id }) { book ->
                            BookRowCard(
                                book = book,
                                selected = inSelectMode && book.id in vm.selection.selected,
                                onClick = {
                                    if (inSelectMode) vm.selectionToggle(book.id)
                                    else nav.navigate(Routes.reader(book.id, book.chapterIndex, book.uri))
                                },
                                onLongClick = {
                                    if (!inSelectMode) vm.selectionToggle(book.id)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    // ---------- 批量操作栏 ----------
    if (inSelectMode) {
        BatchActionBar(
            selection = vm.selection,
            onToggleSelectAll = {
                vm.selectionSelectAll(currentBookIds(books, groups, vm))
            },
            onInvert = {
                vm.selectionInvert(currentBookIds(books, groups, vm))
            },
            onMove = { showMoveDialog = true },
            onDelete = { vm.selectionRequestDelete() },
            onCache = {
                vm.enqueueBatchCache(vm.selection.selected)
                vm.selectionClear()
            }
        )
    }

    // ---------- 分组新建 / 重命名 ----------
    if (editGroupId != null) {
        val g = groups?.firstOrNull { it.id == editGroupId }
        var nameText by remember(editGroupId) { mutableStateOf(g?.name ?: "") }
        AlertDialog(
            onDismissRequest = { editGroupId = null },
            title = { Text("重命名分组", fontSize = 17.sp) },
            text = {
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { nameText = it },
                    label = { Text("分组名") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.renameGroup(editGroupId ?: 0, nameText)
                    editGroupId = null
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editGroupId = null }) { Text("取消") }
            }
        )
    }

    // ---------- 删除分组确认 ----------
    if (deleteGroupId != null) {
        val g = groups?.firstOrNull { it.id == deleteGroupId }
        AlertDialog(
            onDismissRequest = { deleteGroupId = null },
            title = { Text("删除分组", fontSize = 17.sp) },
            text = { Text("删除「${g?.name ?: ""}」？组内书籍将回到未分组。", fontSize = 14.sp) },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteGroup(deleteGroupId ?: 0)
                    deleteGroupId = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteGroupId = null }) { Text("取消") }
            }
        )
    }

    // ---------- 移动分组选择（批量共用） ----------
    MoveGroupDialog(
        visible = showMoveDialog,
        groups = (groups ?: emptyList()).toGroupInfos(),
        onPick = { gid ->
            vm.moveBooks(sel.selected, gid)
            showMoveDialog = false
        },
        onDismiss = { showMoveDialog = false }
    )

    // 删除确认（批量，二次确认）
    if (sel.deleteConfirmPending) {
        AlertDialog(
            onDismissRequest = { vm.selectionCancelDelete() },
            title = { Text("批量删除", fontSize = 17.sp) },
            text = { Text("确定删除选中的 ${sel.count} 本书吗？阅读进度将一并删除。") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteBooks(sel.selected)
                    vm.selectionClear()
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { vm.selectionCancelDelete() }) { Text("取消") }
            }
        )
    }

    // 分组名输入（新建）
    if (createOpen) {
        var nameText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { createOpen = false },
            title = { Text("新建分组", fontSize = 17.sp) },
            text = {
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { nameText = it },
                    label = { Text("分组名") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.createGroup(nameText)
                    createOpen = false
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { createOpen = false }) { Text("取消") }
            }
        )
    }
}

private fun keyOf(item: ShelfItem): String = when (item) {
    is ShelfItem.Header -> "g${item.node.group.id}"
    is ShelfItem.Book -> "b${item.bookId}"
}

/** 当前视图下可见书架书 id 列表（全选/反选的作用域） */
private fun currentBookIds(
    books: List<BookEntity>?,
    groups: List<BookGroupEntity>?,
    vm: ShelfViewModel
): List<Long> {
    val list = books ?: return emptyList()
    val g = (groups ?: emptyList()).toGroupInfos()
    return when (vm.viewMode) {
        ShelfViewMode.ALL -> buildShelfItems(
            list.map { it.id to it.groupId }, g, ShelfViewMode.ALL, vm.collapsedSet()
        ).filterIsInstance<ShelfItem.Book>().map { it.bookId }
        ShelfViewMode.UNGROUPED -> booksForGroupView(
            list.map { it.id to it.groupId }, g, UNGROUPED_ID
        )
        ShelfViewMode.GROUP -> booksForGroupView(
            list.map { it.id to it.groupId }, g, vm.viewGroupId
        )
    }
}

/** 批量操作底栏：全选 / 反选 / 移动分组 / 删除（二次确认） / 加入缓存 */
@Composable
private fun BatchActionBar(
    selection: BatchSelection,
    onToggleSelectAll: () -> Unit,
    onInvert: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onCache: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onToggleSelectAll, enabled = !selection.isEmpty) { Text("全选") }
        TextButton(onClick = onInvert) { Text("反选") }
        TextButton(onClick = onMove, enabled = !selection.isEmpty) {
            Icon(Icons.Filled.DriveFileMove, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("移动")
        }
        TextButton(onClick = onDelete, enabled = !selection.isEmpty) {
            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                if (selection.deleteConfirmPending) "再点确认" else "删除",
                color = if (selection.deleteConfirmPending) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface
            )
        }
        TextButton(onClick = onCache, enabled = !selection.isEmpty) {
            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("缓存")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupChipsRow(
    groups: List<io.lanread.app.shelf.GroupInfo>,
    mode: ShelfViewMode,
    viewGroupId: Long,
    onSelect: (ShelfViewMode, Long) -> Unit,
    onEdit: (io.lanread.app.shelf.GroupInfo) -> Unit,
    onCreate: () -> Unit
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            FilterChip(
                label = "全部",
                selected = mode == ShelfViewMode.ALL,
                onClick = { onSelect(ShelfViewMode.ALL, UNGROUPED_ID) }
            )
        }
        item {
            FilterChip(
                label = "未分组",
                selected = mode == ShelfViewMode.UNGROUPED,
                onClick = { onSelect(ShelfViewMode.UNGROUPED, UNGROUPED_ID) }
            )
        }
        items(groups, key = { it.id }) { g ->
            FilterChip(
                label = g.name,
                selected = mode == ShelfViewMode.GROUP && viewGroupId == g.id,
                onClick = { onSelect(ShelfViewMode.GROUP, g.id) },
                onLongClick = { onEdit(g) }
            )
        }
        item {
            FilterChip(label = "＋分组", selected = false, onClick = onCreate)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick ?: {})
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupHeaderRow(
    name: String,
    count: Int,
    collapsed: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (collapsed) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (collapsed) "展开" else "折叠",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "$name（$count）",
            fontFamily = LanType.Display,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** 单本移动分组对话框：列出全部目标（含未分组）；供书架与书籍详情共用 */
@Composable
fun MoveGroupDialog(
    visible: Boolean,
    groups: List<io.lanread.app.shelf.GroupInfo>,
    onPick: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    if (!visible) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移动到分组", fontSize = 17.sp) },
        text = {
            Column {
                MoveTargetRow("未分组", UNGROUPED_ID, onPick)
                groups.forEach { g ->
                    MoveTargetRow(g.name, g.id, onPick)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MoveTargetRow(name: String, gid: Long, onPick: (Long) -> Unit) {
    Text(
        name,
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = { onPick(gid) })
            .padding(vertical = 12.dp),
        fontSize = 14.sp
    )
}

/**
 * 书架条目（v0.4.13，按参考图重设计；v0.4.23 视觉重绘）：单列列表——左侧 3:4 圆角封面（无封面回退书名首字底纹），
 * 右侧书名/作者/进度/最新章节/两行简介。长按进入多选（或书籍详情）。
 * 签名元素：条目左缘 4dp 书脊色带（按书 id 固定四色系之一——每本书有自己的书脊）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookRowCard(
    book: BookEntity,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 0.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 书脊色带：左缘 4dp 竖色带（v0.4.23 签名元素）
        Box(
            Modifier
                .width(4.dp)
                .height(88.dp)
                .background(SpinePalette.of(book.id))
        )
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .width(66.dp)
                .height(88.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (book.coverUrl.isNotBlank()) {
                coil.compose.AsyncImage(
                    model = book.coverUrl,
                    contentDescription = "封面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    book.title.take(1),
                    fontFamily = LanType.Display,
                    fontSize = 26.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // 多选角标
            if (selected) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "已选中",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                book.title,
                fontFamily = rememberReaderFontFamily().takeIf { it != FontFamily.Default }
                    ?: LanType.Display,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "作者：${book.author.ifBlank { if (book.type == 0) "本地导入" else "佚名" }}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "已读至第 ${book.chapterIndex + 1} 章",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (book.latestChapter.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    "最新：${book.latestChapter}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (book.intro.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    book.intro,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun List<BookGroupEntity>.toGroupInfos(): List<io.lanread.app.shelf.GroupInfo> =
    map { io.lanread.app.shelf.GroupInfo(it.id, it.name, it.sortOrder) }
