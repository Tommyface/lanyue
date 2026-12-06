package io.lanread.app.ui

import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

object Routes {
    const val SHELF = "shelf"
    const val SEARCH = "search"
    const val SOURCES = "sources"
    const val SETTINGS = "settings"
    const val RSS = "rss"
    const val RSS_ARTICLE = "rssArticle/{index}"
    const val EXPLORE = "explore"
    const val BOOK = "book/{bookId}"
    const val PREVIEW = "preview/{hit}"
    const val READER = "reader/{bookId}?chapter={chapter}&url={url}"
    const val REPO = "repo"
    const val REPLACE_RULES = "replaceRules"
    const val VIDEO = "video?url={url}&title={title}"
    /** L2-2：同步历史（每次同步一行，冲突行可点进详情）。 */
    const val SYNC_HISTORY = "syncHistory"
    /** L2-1：一次同步的冲突裁决页。 */
    const val SYNC_CONFLICTS = "syncConflicts/{syncId}"

    fun syncConflicts(syncId: String) = "syncConflicts/" + android.net.Uri.encode(syncId)

    fun book(bookId: Long) = "book/$bookId"
    fun video(url: String, title: String): String =
        "video?url=${android.net.Uri.encode(url)}&title=${android.net.Uri.encode(title)}"
    fun preview(hit: io.lanread.app.source.SourceRepository.SearchHit): String =
        "preview/" + android.net.Uri.encode(
            io.lanread.app.source.BookSourceParser.json.encodeToString(
                io.lanread.app.source.SourceRepository.SearchHit.serializer(), hit
            )
        )
    fun reader(bookId: Long, chapter: Int, url: String) =
        "reader/$bookId?chapter=$chapter&url=${android.net.Uri.encode(url)}"
}

@Composable
fun AppNav(conflictSyncId: String? = null) {
    val nav: NavHostController = rememberNavController()
    // 通知点击带进来的冲突 ID：只在值变化时跳一次，用户返回后不会被反复拽回冲突页
    androidx.compose.runtime.LaunchedEffect(conflictSyncId) {
        if (!conflictSyncId.isNullOrBlank()) {
            nav.navigate(Routes.syncConflicts(conflictSyncId))
        }
    }
    NavHost(navController = nav, startDestination = Routes.SHELF) {
        composable(Routes.SHELF) { ShelfScreen(nav) }
        composable(Routes.SEARCH) { SearchScreen(nav) }
        composable(Routes.SOURCES) { SourceScreen(nav) }
        composable(Routes.SETTINGS) { SettingsScreen(nav) }
        composable(Routes.SYNC_HISTORY) { SyncHistoryScreen(nav) }
        composable(
            Routes.SYNC_CONFLICTS,
            arguments = listOf(navArgument("syncId") { type = NavType.StringType })
        ) { entry ->
            SyncConflictScreen(nav, entry.arguments?.getString("syncId") ?: "")
        }
        composable(Routes.RSS) { RssScreen(nav) }
        composable(Routes.EXPLORE) { ExploreScreen(nav) }
        composable(
            Routes.RSS_ARTICLE,
            arguments = listOf(navArgument("index") { type = NavType.IntType })
        ) { entry ->
            RssArticleScreen(nav, entry.arguments?.getInt("index") ?: 0)
        }
        composable(
            Routes.BOOK,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            BookScreen(nav, entry.arguments?.getLong("bookId") ?: 0L)
        }
        composable(
            Routes.PREVIEW,
            arguments = listOf(navArgument("hit") { type = NavType.StringType })
        ) { entry ->
            val hit = runCatching {
                io.lanread.app.source.BookSourceParser.json.decodeFromString(
                    io.lanread.app.source.SourceRepository.SearchHit.serializer(),
                    entry.arguments?.getString("hit") ?: ""
                )
            }.getOrNull()
            BookScreen(nav, 0L, hit)
        }
        composable(Routes.REPO) { RepoScreen(nav) }
        composable(Routes.REPLACE_RULES) { ReplaceRulesScreen(nav) }
        composable(
            Routes.VIDEO,
            arguments = listOf(
                navArgument("url") { type = NavType.StringType },
                navArgument("title") { type = NavType.StringType; defaultValue = "" }
            )
        ) { entry ->
            VideoPlayerScreen(
                nav,
                entry.arguments?.getString("url") ?: "",
                entry.arguments?.getString("title") ?: ""
            )
        }
        composable(
            Routes.READER,
            arguments = listOf(
                navArgument("bookId") { type = NavType.LongType },
                navArgument("chapter") { type = NavType.IntType; defaultValue = 0 },
                navArgument("url") { type = NavType.StringType; defaultValue = "" }
            )
        ) { entry ->
            ReaderScreen(
                nav = nav,
                bookId = entry.arguments?.getLong("bookId") ?: 0L,
                chapterArg = entry.arguments?.getInt("chapter") ?: 0,
                urlArg = entry.arguments?.getString("url") ?: ""
            )
        }
    }
}
