package io.lanread.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

// 阅读页顶栏：返回 + 书名 + 收起菜单
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderTopBar(
    title: String,
    theme: ReaderTheme,
    onBack: () -> Unit,
    onCollapse: () -> Unit
) {
    TopAppBar(
        title = {
            Text(
                title,
                color = theme.text,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = theme.text)
            }
        },
        actions = {
            IconButton(onClick = onCollapse) {
                Icon(Icons.AutoMirrored.Filled.List, "收起菜单", tint = theme.dim)
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = theme.bg)
    )
}
