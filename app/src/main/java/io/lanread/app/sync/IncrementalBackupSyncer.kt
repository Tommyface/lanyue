package io.lanread.app.sync

import android.content.Context
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.Prefs
import io.lanread.app.source.BackupData
import io.lanread.app.source.BackupRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 增量基线的持久化。
 *
 * 与单文件时代那个已移除的基线实现共用一个 SharedPreferences 文件，但 key 不同
 * （`syncBaseline` 是单文件时代的基线，`incrementalBaseline` 是分片时代的）。
 * 旧 key 不主动清理：用户装回旧版本客户端时老基线还在，不会因为升级过一次
 * 就退化成「重新合并一遍」。
 */
class PrefsIncrementalBaselineStore(context: Context) : IncrementalBaselineStore {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): IncrementalBaseline =
        IncrementalBaselineCodec.decode(prefs.getString(KEY_BASELINE, null)) ?: IncrementalBaseline()

    override fun save(baseline: IncrementalBaseline) {
        prefs.edit().putString(KEY_BASELINE, IncrementalBaselineCodec.encode(baseline)).apply()
    }

    companion object {
        private const val PREFS_NAME = "lanread_sync"
        private const val KEY_BASELINE = "incrementalBaseline"

        /** 切回旧链路时清掉增量基线，避免两侧基线各说各话。 */
        fun clear(context: Context) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_BASELINE)
                .apply()
        }
    }
}

/**
 * L1-2 的生产入口：`SyncWorker` 改成调这里的 [sync]。
 *
 * 与已被取代的整库同步（`BackupSyncer.sync`，L2-9 移除）的差别只有一个 —— 云端协议从「单文件覆盖」变成「分片 + 清单」。
 * 三层组装刻意保持同构，方便日后把两个入口合并成一个：
 * ```
 *   RepositoryLocalBackup  ← 本地库（不变）
 *   WebDavStore            ← 远端（分片存储，新增）
 *   PrefsIncrementalBaselineStore ← 基线（分片哈希，新增）
 * ```
 */
object IncrementalBackupSyncer {

    /**
     * 执行一次增量同步。
     *
     * @throws WebDavException 网络/鉴权/熔断时抛出。
     * @throws SyncFormatException 云端清单或分片不可解析、与清单不一致。
     * @throws UnsupportedSchemaException 云端备份来自更高版本的澜阅。
     */
    suspend fun sync(context: Context, force: Boolean = false): IncrementalOutcome =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val server = Prefs.webdavUrl(app).trim()
            if (server.isEmpty()) throw WebDavException("未配置 WebDAV 地址")

            val snapshotDir = File(app.filesDir, "sync-snapshots")
            val engine = IncrementalSyncEngine(
                local = RepositoryLocalBackup(BackupRepository(AppDatabase.get(app))),
                store = WebDavStore(
                    WebDavTransport(
                        server = server,
                        user = Prefs.webdavUser(app),
                        pass = Prefs.webdavPass(app),
                    ),
                ),
                baselineStore = PrefsIncrementalBaselineStore(app),
                onBeforeApply = { localSnapshot -> SyncSnapshots.write(snapshotDir, localSnapshot) },
                // 每轮同步现读一次：用户可能刚在冲突页做完选择，不能拿旧快照
                decisions = { SyncConflictDecisionStore.load(app) },
                // L2-3：墓碑不传，删除就永远只能靠「这一端没有」去猜，删了又会被并集拉回来
                tombstones = TombstoneStoreHandle.of(app),
                deviceId = { DeviceIds.value(app) },
            )
            engine.sync(force = force)
        }

    /** 探测连通性，供设置页「测试连接」按钮复用，返回可直接展示的中文原因或 null。 */
    fun test(server: String, user: String, pass: String): String? =
        WebDavClient(server = server, user = user, pass = pass).test()

    /**
     * L1-3 预检：保存 WebDAV 配置前先看一眼这个目录能不能用。
     *
     * 放在「保存配置 / 点测试连接」这一步，而不是每次同步前 ——
     * 每次同步多一次 PROPFIND 换不来新信息（目录结构不会天天变），
     * 只在用户刚填地址时提示一次就够了。
     *
     * 真正的安全兜底不在预检里：就算用户跳过预检直接同步，
     * 云端 manifest 归属不对时引擎也会在解析阶段抛 [SyncFormatException] 中止，
     * 不会覆盖别人的分片。
     *
     * @throws WebDavException 未配置地址、鉴权失败或网络错误。
     */
    suspend fun preflight(context: Context): PreflightReport = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val server = Prefs.webdavUrl(app).trim()
        if (server.isEmpty()) throw WebDavException("未配置 WebDAV 地址")
        val transport = WebDavTransport(
            server = server,
            user = Prefs.webdavUser(app),
            pass = Prefs.webdavPass(app),
        )
        WebDavPreflight.check(server, WebDavPreflightRemote(transport))
    }

    /**
     * L1-4：执行一次同步，并把结果落成 [SyncConflictRecord]（含冲突副本）。
     *
     * 设置页的「立即同步」和后台 `SyncWorker` 都走这里 ——
     * 「界面上看到的数字」和「通知里的数字」必须是同一份，
     * 否则用户会怀疑自己点的同步和后台跑的不是一件事。
     *
     * 落盘失败不影响返回值：记录只是诊断信息，[SyncConflictStore.save] 内部已兜底。
     */
    suspend fun syncAndRecord(
        context: Context,
        now: Long = System.currentTimeMillis(),
        /** 解决冲突后置 true：即使两端都没变也要重走一次合并，把裁决结果推上云端。 */
        force: Boolean = false,
    ): SyncConflictRecord = withContext(Dispatchers.IO) {
        val outcome = try {
            sync(context, force = force)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // L2-2：失败也要进历史 —— 「上次同步是几点、为什么没成」是用户排查的第一条线索。
            // 失败没有冲突目录可写，所以只落一条历史；异常继续抛给调用方维持原有行为。
            SyncHistoryStore.recordFailure(context, e.message ?: e::class.java.simpleName, now)
            throw e
        }
        val record = SyncConflictRecord(
            syncId = SyncConflictStore.newId(context, now),
            finishedAt = now,
            actionName = outcome.action.name,
            message = outcome.message,
            pushed = outcome.uploadedFiles,
            pulled = outcome.downloadedFiles,
            deleted = outcome.deletedFiles,
            totalFiles = outcome.totalFiles,
            localApplied = outcome.localApplied,
            conflicts = outcome.stats?.conflictDetails.orEmpty(),
            resolved = outcome.stats?.resolvedConflicts ?: 0,
            deletedEntities = outcome.propagatedDeletions,
        )
        val saved = SyncConflictStore.save(context, record)
        // 先存冲突详情、再写历史：历史条目引用的 syncId 必须已经存在，
        // 否则「刚同步完点历史」会看到一条指向已清理目录的记录。
        SyncHistoryStore.record(context, saved)
        saved
    }

    /**
     * 一次冲突裁决的完整结果。
     *
     * 分成「本地已改」与「云端已对齐」两段，是因为这两步可以分开失败：
     * 网络断了也能先把选择落到本机，下次同步自动生效 —— 用户不该因为网盘抽风就白点一次。
     */
    data class ResolveOutcome(
        /** 本地侧的结果，可直接展示。 */
        val message: String,
        val decision: ConflictDecision,
        /** 裁决后重跑同步的记录；同步失败时为 null。 */
        val record: SyncConflictRecord? = null,
        /** 同步失败原因；成功时为 null。 */
        val syncError: String? = null,
    ) {
        val synced: Boolean get() = record != null
    }

    /**
     * L2-1：应用用户对一条冲突的选择，并立刻重跑一次同步。
     *
     * 三步顺序不能变：
     * 1. 改本地库 —— 让本地数据真的符合用户意图；
     * 2. 存裁决 —— 保证下一轮合并不再把这处分歧报回来；
     * 3. 强制同步 —— 把结果推到云端，避免「本机对了、云端还是旧的」。
     *
     * 第 3 步失败不回滚前两步：本地已经按用户意愿改好了，裁决也记下了，
     * 下一轮同步会自然把差异推上去。回滚反而会让用户的选择凭空消失。
     *
     * @throws ConflictResolver.UnresolvableException 旧记录没有 key、副本损坏、目标已被删除。
     */
    suspend fun resolveConflict(
        context: Context,
        record: SyncConflictRecord,
        conflict: SyncConflict,
        choice: ConflictChoice,
        now: Long = System.currentTimeMillis(),
    ): ResolveOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val resolved = ConflictResolver.resolve(conflict, choice, record.syncId, now)
        val localMessage = resolved.plan?.let { LocalConflictApplier(AppDatabase.get(app)).apply(it) }
            ?: resolved.message

        val saved = SyncConflictDecisionStore.put(app, resolved.decision)
        // 存储兜底不抛异常，所以必须回头看有没有真的记住：没记住的话本次本地改动是生效的，
        // 但下一轮合并看不到裁决，同一条分歧会再问一次 —— 这要明确告诉用户，不能假装完成。
        val persisted = saved.containsKey(resolved.decision.key)
        val message = if (persisted) {
            localMessage
        } else {
            "$localMessage（这次选择没能存下来，下次同步可能再问一次）"
        }

        try {
            ResolveOutcome(
                message = message,
                decision = resolved.decision,
                record = syncAndRecord(app, now = now, force = true),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ResolveOutcome(
                message = message,
                decision = resolved.decision,
                syncError = e.message ?: e::class.java.simpleName,
            )
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /**
     * 把云端旧版整库文件并入本地书架。
     *
     * 为什么需要它：manifest 一旦存在，同步就只认分片，不再读 `lanread-backup.json`。
     * 混用期里老设备往 legacy 写的新书因此不会自动进来，只能靠用户手动点一次。
     * 这里刻意不自动执行 —— 每轮下载几 MB 的 legacy 会把「0 传输」这个验收目标毁掉。
     *
     * 并入只改本地，不推送云端；下一次 [sync] 会把差异按分片推上去。
     *
     * @return 可直接展示的中文结果。
     * @throws SyncFormatException 本地导出或云端 legacy 不可解析。
     * @throws UnsupportedSchemaException 云端 legacy 来自更高版本的澜阅。
     */
    suspend fun mergeLegacy(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val server = Prefs.webdavUrl(app).trim()
        if (server.isEmpty()) return@withContext "未配置 WebDAV 地址"

        val store = WebDavStore(
            WebDavTransport(server = server, user = Prefs.webdavUser(app), pass = Prefs.webdavPass(app)),
        )
        val entry = store.read(BackupLayout.LEGACY)
        if (!entry.exists || entry.bytes == null) return@withContext "云端没有 ${BackupLayout.LEGACY}"

        val remote = IncrementalSyncEngine.decodeLegacy(entry.bytes)

        val local = RepositoryLocalBackup(BackupRepository(AppDatabase.get(app)))
        val localText = local.exportText()
        if (localText.isBlank()) throw SyncFormatException("本地导出为空，已中止并入")
        val localData = try {
            json.decodeFromString(BackupData.serializer(), localText)
        } catch (e: Exception) {
            throw SyncFormatException("本地导出无法解析：${e.message}")
        }

        // 并入也要吃用户已有的裁决，否则「手动并入旧版备份」会把已经选过的分歧重新报一遍
        val (merged, stats) = BackupMerger.merge(localData, remote, SyncConflictDecisionStore.load(app))

        // 覆盖本地之前先留一份快照，和同步主流程保持同一套回滚手段
        SyncSnapshots.write(File(app.filesDir, "sync-snapshots"), localText)
        local.importText(json.encodeToString(BackupData.serializer(), merged))

        "已并入旧版备份：远端书=${stats.booksFromRemote}，进度推进=${stats.progressAdvanced}，" +
            "书源=${stats.sourcesFromRemote}，分组=${stats.groupsFromRemote}"
    }
}
