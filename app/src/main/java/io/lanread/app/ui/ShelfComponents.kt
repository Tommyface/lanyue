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

internal fun keyOf(item: ShelfItem): String = when (item) {
    is ShelfItem.Header -> "g${item.node.group.id}"
    is ShelfItem.Book -> "b${item.bookId}"
}

/** 当前视图下可见书架书 id 列表（全选/反选的作用域） */
internal fun currentBookIds(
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
internal fun BatchActionBar(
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
internal fun GroupChipsRow(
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
internal fun GroupHeaderRow(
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
internal fun BookRowCard(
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

internal fun List<BookGroupEntity>.toGroupInfos(): List<io.lanread.app.shelf.GroupInfo> =
    map { io.lanread.app.shelf.GroupInfo(it.id, it.name, it.sortOrder) }
