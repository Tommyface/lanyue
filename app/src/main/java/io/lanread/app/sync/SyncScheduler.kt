package io.lanread.app.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.Prefs
import io.lanread.app.data.SyncPrefs
import io.lanread.app.source.BackupRepository
import io.lanread.app.source.WebDav
import io.lanread.app.shelf.ChapterCacheStore
import java.util.concurrent.TimeUnit

/**
 * Periodic WebDAV backup worker. Silently skips when WebDAV is not configured;
 * any network failure returns retry per WorkManager policy.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val server = Prefs.webdavUrl(app)
        if (server.isBlank()) return Result.success()
        return try {
            val json = BackupRepository(AppDatabase.get(app)).exportText()
            WebDav.backup(server, Prefs.webdavUser(app), Prefs.webdavPass(app), json)
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

/** Periodic background cache-ahead worker for a single online book. */
class CacheWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val bookId = inputData.getLong(KEY_BOOK_ID, 0L)
        if (bookId <= 0L) return Result.success()
        val db = AppDatabase.get(app)
        val book = db.bookDao().byId(bookId) ?: return Result.success()
        if (book.type == 0) return Result.success()
        val ahead = SyncPrefs.autoCacheAhead(app)
        val already = ChapterCacheStore.cachedIndexes(app, bookId)
        // Chapter urls need the TOC; resolve via SourceRepository.
        val repo = io.lanread.app.source.SourceRepository(db, app)
        return try {
            val info = repo.bookInfo(book.sourceId, book.uri)
            val tocUrl = info?.tocUrl ?: book.uri
            val chapters = repo.toc(book.sourceId, tocUrl)
            val start = (book.chapterIndex + 1).coerceAtLeast(0)
            val end = (start + ahead - 1).coerceAtMost(chapters.size - 1)
            for (i in start..end) {
                if (i in already) continue
                val url = chapters.getOrNull(i)?.url ?: continue
                val raw = repo.content(book.sourceId, url)
                val cleaned = repo.applyReplace(raw, repo.sourceUrlOf(book.sourceId), book.sourceName)
                ChapterCacheStore.write(app, bookId, i, cleaned)
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_BOOK_ID = "bookId"
    }
}

/**
 * WorkManager scheduling entry points. Periodic backup uses a unique work name
 * with KEEP policy so re-scheduling never duplicates; Doze compatibility comes
 * from WorkManager's periodic constraints by design.
 */
object SyncScheduler {
    private const val UNIQUE_BACKUP = "lanread-auto-backup"
    private const val UNIQUE_CACHE_PREFIX = "lanread-auto-cache-"

    fun applyBackupSchedule(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (!SyncPrefs.autoBackupEnabled(context)) {
            wm.cancelUniqueWork(UNIQUE_BACKUP)
            return
        }
        val hours = SyncPrefs.autoBackupIntervalHours(context).coerceAtLeast(1)
        wm.enqueueUniquePeriodicWork(
            UNIQUE_BACKUP,
            ExistingPeriodicWorkPolicy.UPDATE,
            androidx.work.PeriodicWorkRequestBuilder<SyncWorker>(hours.toLong(), TimeUnit.HOURS)
                .setConstraints(
                    androidx.work.Constraints.Builder()
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .build()
                )
                .build()
        )
    }

    fun enqueueBookCache(context: Context, bookId: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_CACHE_PREFIX + bookId,
            androidx.work.ExistingWorkPolicy.KEEP,
            androidx.work.OneTimeWorkRequestBuilder<CacheWorker>()
                .setConstraints(
                    androidx.work.Constraints.Builder()
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .build()
                )
                .setInputData(androidx.work.workDataOf(CacheWorker.KEY_BOOK_ID to bookId))
                .build()
        )
    }

    fun cancelBookCache(context: Context, bookId: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_CACHE_PREFIX + bookId)
    }
}
