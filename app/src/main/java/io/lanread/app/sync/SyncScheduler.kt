package io.lanread.app.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.Prefs
import io.lanread.app.data.SyncPrefs
import io.lanread.app.shelf.ChapterCacheStore
import java.util.concurrent.TimeUnit

/**
 * Periodic WebDAV backup worker.
 *
 * 改造点（L1-2 / L1-4）：
 * - 同步协议从「整库导出 → PUT 覆盖」换成 [IncrementalBackupSyncer] 的分片增量同步；
 * - 走 [IncrementalBackupSyncer.syncAndRecord]，所以后台跑出来的数字和设置页
 *   「立即同步」看到的是同一份，避免用户怀疑「后台和手点干的不是一件事」；
 * - 结果落一条系统通知（成功与失败都有），后台同步不再是黑盒；
 * - 失败是否重试交给 [SyncRetryPolicy]：密码错、格式不对这类重试无意义的错误
 *   直接结束，只有网络层问题才 `Result.retry()`。
 *
 * 未配置 WebDAV 时静默成功，与改造前一致 —— 定时任务开着但还没填地址不该报错。
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val server = Prefs.webdavUrl(app).trim()
        if (server.isEmpty()) return Result.success()
        return try {
            val record = IncrementalBackupSyncer.syncAndRecord(app)
            SyncNotifier.notifyResult(app, record)
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // WorkManager 取消任务时不要吞掉 CancellationException，否则会被当成普通失败再重试
            throw e
        } catch (e: Exception) {
            SyncNotifier.notifyFailure(app, e.message ?: e::class.java.simpleName, "")
            if (SyncRetryPolicy.shouldRetry(e)) Result.retry() else Result.success()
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
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // v0.4.65：区分永久失败——旧版无差别 Result.retry()，书源已删/URL 永久失效的
            // 书会被 WorkManager 按退避策略反复重试到天荒地老，白耗流量与电量。
            if (SyncRetryPolicy.shouldRetry(e)) Result.retry() else Result.success()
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
            SyncPrefs.setScheduledBackupHours(context, -1)
            return
        }
        val hours = SyncPrefs.autoBackupIntervalHours(context).coerceAtLeast(1)
        // v0.4.65：只有"间隔真的改了"才用 UPDATE 重建任务；否则 KEEP。
        // 旧版每次进入设置页都 UPDATE，会把周期任务的已有排期与退避状态重置，
        // 用户以为"每天备份"，实际每次打开设置都被重新计时，长期不触发。
        val lastHours = SyncPrefs.scheduledBackupHours(context)
        val policy = if (lastHours == hours) ExistingPeriodicWorkPolicy.KEEP
        else ExistingPeriodicWorkPolicy.UPDATE
        if (lastHours != hours) SyncPrefs.setScheduledBackupHours(context, hours)
        wm.enqueueUniquePeriodicWork(
            UNIQUE_BACKUP,
            policy,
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
