package io.lanread.app.sync

import io.lanread.app.source.BackupData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** 412：另一个设备刚好在写，重新走一轮即可（重新读清单 → 重新合并）。 */
private class PreconditionConflict : Exception()

/** L1-2 的同步结果。字段沿用 L1-1 单文件时代的结果结构（动作 + 提示 + 统计），让结果 UI 与历史记录共用一套渲染。 */
data class IncrementalOutcome(
    val action: SyncAction,
    val message: String,
    /** 本次真正 PUT 成功的分片数。 */
    val uploadedFiles: Int = 0,
    /** 本次真正 GET 的分片数（复用了本地同内容的片段不计）。 */
    val downloadedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val stats: MergeStats? = null,
    val localApplied: Boolean = false,
    /** L2-3：本轮按墓碑删除的实体数（书 + 书源），用于结果文案与历史列表。 */
    val propagatedDeletions: Int = 0,
    /** 同步完成后云端应有的分片总数，用于「第二次同步 0 传输」的自证。 */
    val totalFiles: Int = 0,
) {
    /** 本次实际传输的分片数。验收口径：连续两次同步，第二次应为 0。 */
    val transferredFiles: Int get() = uploadedFiles + downloadedFiles + deletedFiles
}

/**
 * 增量同步引擎（L1-2 核心，L2-3 加入删除传播）。
 *
 * ## 它替代了什么
 *
 * 改造前：`SyncWorker` → `BackupRepository.exportText()` → `PUT lanread-backup.json`。
 * 无论改了 1 本书还是 1000 本，都是整库重传，而且**没有并发保护** —— 两台设备同时同步，
 * 后写的静默覆盖前一个。
 *
 * 改造后：云端是一组分片 + 一份清单，同步时只碰变化的分片。
 *
 * ## 决策表
 *
 * 设：
 * - `remoteChanged` = 清单 ETag / 清单内容哈希与基线不同；
 * - `localChanged` = 本地分片哈希表与基线不同（增、删、改、墓碑变化任一）。
 *
 * | 清单 | 旧版文件 | localChanged | remoteChanged | 动作 |
 * | --- | --- | --- | --- | --- |
 * | 无 | 无 | * | * | 首传：全部分片 + 墓碑 + 清单（`If-None-Match: *`） |
 * | 无 | 有 | * | * | 旧版迁移：解析 `lanread-backup.json` → 与本地合并 → 建 v2 布局 |
 * | 有 | * | false | false | `NO_CHANGE`，**0 传输** |
 * | 有 | * | true | false | 只推变化分片 + 清单（`If-Match`） |
 * | 有 | * | false | true | 只拉变化分片 → 覆盖本地（熔断保护） |
 * | 有 | * | true | true | 拉变化分片 → 实体级合并 → 推合并结果 |
 *
 * ## 三条贯穿全流程的安全约束
 *
 * 1. **清单是提交点**：先传分片、最后传清单。清单没更新，另一台设备看不到半成品；
 *    中断只会留下无人引用的孤儿分片，下一轮会被正常覆盖，不会造成「读到半个库」。
 * 2. **拉下来的分片必须验哈希**：清单说这片是什么内容，就必须是什么内容。
 *    不一致说明有设备正在写（或网盘做了转换），立刻中止，绝不落库。
 * 3. **覆盖本地前必过熔断**：远端书数异常骤减时只报警不动库 —— 对应拾页的误删熔断。
 *    注意熔断只看「墓碑解释不了的那部分减少」，合法的删除传播不会被当成事故拦下。
 *
 * ## L2-3：删除为什么会「复活」，以及怎么修
 *
 * L1-2 的合并是**并集**。A 删掉一本书后，B 同步时看到「本地有、云端没有」，
 * 并集的结果是有 —— 删除被撤销，而且是每同步一次撤销一次。原因是「被删了」和
 * 「我还没同步到」在数据上长得一模一样。
 *
 * L2-3 给删除本身留了一条记录（[Tombstone]），它随清单一起传播。合并前先按墓碑
 * 把两端的「已删实体」裁掉，并集自然带不回它们（见 [TombstonePruner]）。
 *
 * 三段式：
 * 1. **自己删了什么**：基线里的书键集 − 当前本地书 = 删除，生成墓碑（[TombstoneDiff]）。
 *    超过阈值就中止，防止「本地库被清空」被当成「用户删光了书」同步出去。
 * 2. **大家删了什么**：本地墓碑 ∪ 云端墓碑，按时间取最新，先裁剪本地、再裁剪远端。
 * 3. **把事实写回去**：墓碑片随分片一起上传，基线同时记下新的书键集。
 *
 * ## 已知边界
 *
 * - 两台设备**从没同步成功过**、且其中一台已删书：没有基线就没有差分依据，
 *   这次删除不传播（需要 [TombstoneRecorder] 在删除入口显式记账才能补上）。
 * - 墓碑 TTL 180 天（书源 30 天）：超过 TTL 仍离线的设备重新上线，删除仍可能被带回来。
 *   这是「无限保留墓碑」与「云端被墓碑占满」之间的折中，见 [TombstonePolicy]。
 * - 书源没有时间戳，墓碑存活期内「删掉再加回同一个 url」会被再删一次。
 */
class IncrementalSyncEngine(
    private val local: LocalBackup,
    private val store: RemoteStore,
    private val baselineStore: IncrementalBaselineStore,
    /** 覆盖本地库之前的钩子，用来落一份回滚快照。 */
    private val onBeforeApply: suspend (String) -> Unit = {},
    private val json: Json = DEFAULT_JSON,
    /** 单个分片的大小上限，防止一份被塞爆的清单把内存打满。 */
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    /** 412 冲突的重试次数（含首次）。 */
    private val maxAttempts: Int = 2,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * L2-1：用户已保存的冲突裁决。合并与拉取两条路径都要用，所以由外部一次性提供。
     *
     * 用工厂而不是 Map，是为了让引擎在**每次同步开始时**读一次磁盘 ——
     * 用户在冲突页点完按钮就立刻同步，拿到的必须是最新裁决，不能是构造引擎时的快照。
     */
    private val decisions: () -> Map<String, ConflictDecision> = { emptyMap() },
    /**
     * L2-3：本地墓碑存储。
     *
     * 默认 [NoTombstoneStore]：不注入时行为与 L2-2 完全一致（不检测、不传播删除），
     * 这样既有的单测与「只想同步数据」的调用点都不需要改动。
     */
    private val tombstones: TombstoneStore = NoTombstoneStore,
    /** 产生墓碑时记录的设备名，仅用于排查「是谁删的」。 */
    private val deviceId: () -> String = { "" },
) {

    /**
     * L2-5：本轮被自动翻回「恢复」的书源 url。
     *
     * 三条主路径（首传 / 推送 / 拉取）都要把它写进结果文案，所以不能是 [syncOnce] 的局部变量；
     * 每轮同步开始时 [syncOnce] 会先 clear()，语义与「每轮新建一个集合」一致。
     */
    private val recoveredSources = LinkedHashSet<String>()

    /**
     * @param force 解决冲突后使用：即使「远端没变、本地也没变」，也要走一次合并，
     *   把裁决结果推到云端。否则云端会一直留着旧值，下一轮同步又会把它当分歧报一次。
     */
    suspend fun sync(force: Boolean = false): IncrementalOutcome =
        withContext(Dispatchers.IO) { runSync(attempt = 0, force = force) }

    private suspend fun runSync(attempt: Int, force: Boolean = false): IncrementalOutcome {
        try {
            return syncOnce(force = force)
        } catch (e: PreconditionConflict) {
            if (attempt + 1 >= maxAttempts) {
                throw WebDavException("云端备份正被其它设备修改，连续 $maxAttempts 次冲突，请稍后重试")
            }
            // 重来一轮：重新读清单、重新组装远端、重新合并。
            // 不能复用上一轮的远端快照 —— 它已经被别的设备改过了。
            return runSync(attempt + 1, force = force)
        }
    }

    private suspend fun syncOnce(force: Boolean = false): IncrementalOutcome {
        val now = clock()
        val localText = local.exportText()
        // raw：本地库的原始内容。裁剪只作用于「将要参与同步的副本」，
        // 不能被裁剪过的数据拿去覆盖数据库当成原始状态。
        val rawLocalData = decodeLocal(localText)
        val baseline = baselineStore.load()
        // 本次同步生效的裁决：进来时读一次，三条路径共用同一份，避免中途磁盘被改导致前后不一致
        val knownDecisions = decisions()

        // ---------- L2-4：删除 vs 阅读进度的裁决 ----------
        // 两段式：本地墓碑先过滤一遍，云端墓碑再过滤一遍（云端可能带回一条新的删除）。
        var deletionConflicts: List<SyncConflict> = emptyList()
        var autoRestored = 0
        // L2-5：本机重新加回、本轮被自动从墓碑里翻回来的书源（每轮清空，见类字段）
        recoveredSources.clear()

        /**
         * L2-5：把「本机删过、现在库里又有」的书源自动翻成恢复。
         *
         * 判据全部在 [SourceResurrectGuard] 里，这里只负责落账与去重统计。
         * 必须在**每一次** merge 之后调用：云端带回来的墓碑照样可能压住本机刚加回来的源。
         */
        fun absorbSourceRestores(set: TombstoneSet): TombstoneSet {
            val urls = SourceResurrectGuard.detect(rawLocalData.sources, set, deviceId())
            if (urls.isEmpty()) return set
            recoveredSources.addAll(urls)
            return set.restoreSources(urls, at = now, device = deviceId())
        }

        /**
         * 把「用户已确认按云端删除」的裁决补成墓碑。
         *
         * 只看裁决、不看当前书架：用户点完删除时本地书已经没了，
         * [DeletionProgressGuard.detect] 就再也看不见它，只能靠这条兜底把删除事实带出去。
         * 时间取「裁决那一刻」，这样用户日后重新加入（addedAt 更新）不会被误删。
         */
        fun applyConfirmedDeletions(set: TombstoneSet): TombstoneSet {
            if (knownDecisions.isEmpty()) return set
            var next = set
            for (decision in knownDecisions.values) {
                if (decision.choice != ConflictChoice.KEEP_REMOTE) continue
                if (!SyncConflict.isDeletionKey(decision.key)) continue
                val mergeKey = SyncConflict.mergeKeyOfDeletion(decision.key)
                if (mergeKey.isBlank()) continue
                val existing = next.tombstoneOf(TombstoneKind.BOOK, mergeKey)
                // 已有的删除记录足够用；但已有的若是「恢复」，必须被这次的裁决盖过去，
                // 否则用户点了「按云端删除」，云端那本书却因为恢复记录还在而留了下来。
                if (existing != null && !existing.restored) continue
                // 老版本记录的裁决没有 decidedAt：退回本轮时间，别造一条 1970 年的墓碑（会被 TTL 立刻清掉）
                val decidedAt = decision.decidedAt.takeIf { it > 0 } ?: now
                // 早就过了 TTL 的裁决不再补：那条删除该传播的窗口早过去了，
                // 补一条马上被 prune 掉的墓碑只会让每轮都白写一次盘
                if (now - decidedAt > TombstonePolicy.TTL_MILLIS) continue
                // 必须严格晚于已有的恢复记录：同一时刻恢复胜出，压不住就等于没删
                val deletedAt = maxOf(decidedAt, (existing?.deletedAt ?: 0L) + 1L)
                next = next.add(
                    Tombstone(
                        kind = TombstoneKind.BOOK,
                        key = mergeKey,
                        deletedAt = deletedAt,
                        device = deviceId(),
                        label = existing?.label.orEmpty(),
                    ),
                )
            }
            return next
        }

        /**
         * 把「这条删除会让本机丢进度」的墓碑摘掉，并收集要报给用户的冲突。
         *
         * 必须在**每一次** merge 之后调用：只摘本地那一次，云端墓碑一合并就又回来了。
         */
        fun absorbGuard(set: TombstoneSet): TombstoneSet {
            val plan = DeletionProgressGuard.evaluate(rawLocalData.books, set, knownDecisions)
            if (plan.conflicts.isNotEmpty()) {
                val known = deletionConflicts.mapTo(HashSet()) { it.key }
                deletionConflicts = deletionConflicts + plan.conflicts.filterNot { it.key in known }
            }
            // 两段评估可能检出同一批书，取最大值而不是累加
            autoRestored = maxOf(autoRestored, plan.resolvedRestored)
            // L2-5：撤销同样是「事实」，必须带时间翻成恢复记录，否则云端那份删除会把书再删一次
            var next = set.restoreBooks(plan.restored, at = now, device = deviceId())
            // 用户确认删除、而书还在本地的情况：本轮裁剪会把它删掉，这里先把墓碑立起来
            for (hit in plan.confirmedDeleted) {
                next = next.add(
                    TombstoneRules.bookTombstone(
                        book = hit.book,
                        // 沿用云端那个删除时间，不要用 now：否则用户之后把书加回来，
                        // addedAt 只要比 now 早就又会被这条墓碑压住
                        deletedAt = hit.tombstone.deletedAt,
                        device = deviceId(),
                    ),
                )
            }
            return absorbSourceRestores(applyConfirmedDeletions(next))
        }

        // ---------- 第 1 段：本机自己删了什么 ----------
        val stored = tombstones.load()
        val detected = detectLocalDeletions(rawLocalData, baseline, now)
        var active = stored.merge(detected).prune(now)
        if (active != stored) {
            // 立刻落盘：哪怕这一轮的网盘操作失败，删除这个事实也不会丢，
            // 下一轮同步照样能把它带出去。
            tombstones.save(active)
        }
        // 先摘一次再落盘：否则「云端要删、本机刚读完」的书会在第 2 段之前被本地裁剪掉
        run {
            val guarded = absorbGuard(active)
            if (guarded != active) {
                active = guarded
                tombstones.save(active)
            }
        }

        var prunedLocal = TombstonePruner.prune(rawLocalData, active)
        var localData = prunedLocal.data
        var localParts = BackupLayout.split(localData, active)
        var localHashes = BackupLayout.hashes(localParts)
        var localNeedsImport = prunedLocal.changed
        // 计数含「本机这一轮新判定的删除」：执行删除的那台设备也该在历史里看到这条记录，
        // 否则用户会以为「我这台删了、但没传上去」。重复检出是幂等的（墓碑按 (kind,key) 去重），
        // 408/412 重试不会把数字累加两次。
        // 计数口径：本轮**新立起来**的墓碑数，而不是「本地裁掉的实体数 + 差分检出的删除数」。
        // 同一本书删一次，裁剪和差分都会各看见它一次，累加会把 1 条删除报成 2 条；
        // 反过来，上一轮就立好的墓碑这轮只是重传，不该再算一次。
        var propagated = active.items.count { item ->
            stored.items.none { it.kind == item.kind && it.key == item.key }
        }

        val manifestEntry = store.read(BackupLayout.MANIFEST)
        if (!manifestEntry.exists) {
            val legacyEntry = store.read(BackupLayout.LEGACY)
            if (!legacyEntry.exists) {
                return firstUpload(
                    localText, localData, localParts, localHashes,
                    active, localNeedsImport, propagated,
                    // 首次上传也要把删除冲突带出去：云端没有布局不代表本机没有「删了但对方还在读」的书
                    deletionConflicts = deletionConflicts,
                    autoRestored = autoRestored,
                )
            }
            // 旧版兼容入口：只在「云端没有 v2 布局」时读一次，读完就按新布局重写云端。
            // 不删除 lanread-backup.json —— 老版本客户端还能读它，删了会让人以为备份丢了。
            val legacyRemote = TombstonePruner.prune(decodeLegacy(legacyEntry.bytes!!), active)
            propagated += legacyRemote.removedEntities
            return mergeAndPush(
                localText = localText,
                localData = localData,
                localHashes = localHashes,
                remoteData = legacyRemote.data,
                remoteHashes = emptyMap(),
                manifestEtag = null,
                downloaded = 1,
                knownTombstones = active,
                propagated = propagated,
                localNeedsImport = localNeedsImport,
                deletionConflicts = deletionConflicts,
                autoRestored = autoRestored,
            )
        }

        val manifestBytes = manifestEntry.bytes!!
        val manifest = BackupManifestCodec.decode(manifestBytes)
        val remoteHashes = manifest.hashes()
        val manifestEtag = manifestEntry.etag.orEmpty()
        val manifestHash = Sha.hex(manifestBytes)

        // ---------- 第 2 段：云端有哪些墓碑 ----------
        val (assembled, downloaded) = assembleRemote(
            localParts = localParts,
            remoteHashes = remoteHashes,
            baselineFiles = baseline.files,
            forceDownloadAll = baseline.isEmpty,
        )

        val mergedTombstones = absorbGuard(active.merge(assembled.tombstones).prune(now))
        if (mergedTombstones != active) {
            active = mergedTombstones
            tombstones.save(active)
            // 云端墓碑可能指向「本地还有、但早就该删」的书：重新裁一次本地。
            // 之前算过的 localHashes 作废 —— 少了一本书，分片哈希肯定变了。
            prunedLocal = TombstonePruner.prune(rawLocalData, active)
            localData = prunedLocal.data
            localParts = BackupLayout.split(localData, active)
            localHashes = BackupLayout.hashes(localParts)
            if (prunedLocal.changed) {
                localNeedsImport = true
            }
            // 云端墓碑合并进来后，删除事实以「新墓碑」为准重算：
            // 同一本书在本地裁一次、云端再裁一次，只是同一条删除的两个落点，不能各算一次。
            propagated = active.items.count { item ->
                stored.items.none { it.kind == item.kind && it.key == item.key }
            }
        }

        val prunedRemote = TombstonePruner.prune(assembled.data, active)
        // 远端被裁掉的实体由上面那批墓碑负责表达，这里不再累加，否则同一本书会被算两次。
        val remoteData = prunedRemote.data

        if (baseline.isEmpty) {
            // 云端已有 v2 布局，但本机是第一次见到（重装、换设备、基线被清）：
            // 拿全量远端做一次合并，之后回到增量。
            return mergeAndPush(
                localText, localData, localHashes,
                remoteData, remoteHashes, manifestEtag, downloaded,
                decisions = knownDecisions,
                knownTombstones = active, propagated = propagated,
                localNeedsImport = localNeedsImport,
                // 重装/换设备也照样要报「对方删了但我这边有进度」，不能因为基线是空的就静默删
                deletionConflicts = deletionConflicts,
                autoRestored = autoRestored,
            )
        }

        val remoteChanged = manifestEtag != baseline.manifestEtag || manifestHash != baseline.manifestHash
        val localChanged = localHashes != baseline.files

        if (!remoteChanged && !localChanged && !force) {
            // 只刷新 ETag（部分网盘每次 GET 的 ETag 形态不同），不产生任何写操作
            // 例外：仍有未裁决的删除冲突时不能静默收敛，否则用户永远看不到这条提示
            if (deletionConflicts.isEmpty()) {
                baselineStore.save(
                    baseline.copy(manifestEtag = manifestEtag, manifestHash = manifestHash, syncedAt = now),
                )
                return IncrementalOutcome(
                    action = SyncAction.NO_CHANGE,
                    message = "云端与本地一致，无需传输",
                    totalFiles = localParts.size,
                    // 「一轮什么都没做」也要给一份空账：调用方（冲突页/结果卡）拿到的
                    // stats 不该因为走了这条捷径就变成 null，否则「没有冲突」和「没算过」分不清
                    stats = MergeStats(),
                )
            }
        }

        if (!remoteChanged && !force) {
            return pushLocal(
                localText, localData, localParts, localHashes, remoteHashes, manifestEtag,
                tombstones = active,
                localNeedsImport = localNeedsImport,
                propagated = propagated,
                deletionConflicts = deletionConflicts,
                autoRestored = autoRestored,
            )
        }

        // force 且远端未变时这里同样成立：分片内容与基线一致，全部走本地复用，实际下载 0 片
        if (!localChanged && !force) {
            return pullRemote(
                localText, localData, remoteData,
                manifestEtag, manifestHash, remoteHashes, downloaded,
                knownDecisions,
                tombstones = active,
                propagated = propagated,
                deletionConflicts = deletionConflicts,
                autoRestored = autoRestored,
            )
        }

        return mergeAndPush(
            localText, localData, localHashes,
            remoteData, remoteHashes, manifestEtag, downloaded,
            knownDecisions,
            knownTombstones = active, propagated = propagated,
            localNeedsImport = localNeedsImport,
            deletionConflicts = deletionConflicts,
            autoRestored = autoRestored,
        )
    }

    // ---------- 三条主路径 ----------

    private suspend fun firstUpload(
        localText: String,
        localData: BackupData,
        localParts: Map<String, ByteArray>,
        localHashes: Map<String, String>,
        tombstones: TombstoneSet,
        localNeedsImport: Boolean,
        propagated: Int,
        deletionConflicts: List<SyncConflict> = emptyList(),
        autoRestored: Int = 0,
    ): IncrementalOutcome {
        // 先分片、后清单：清单是提交点。中途失败只留下孤儿分片，下一轮覆盖即可。
        for (path in localHashes.keys.sorted()) uploadPart(path, localParts.getValue(path))
        val written = putManifest(localData, localParts, localHashes, ifMatch = null)
        saveBaseline(written, localHashes, localData, tombstones)
        if (localNeedsImport) {
            // 本地有书被墓碑压制（删除记账早于落库）：这一轮没有别的路径会写库，
            // 必须在这里补一次导入，否则下一轮又会被重新合并回来。
            onBeforeApply(localText)
            local.importText(encode(localData))
        }
        return IncrementalOutcome(
            action = SyncAction.CREATED,
            message = buildString {
                append("已创建云端增量备份：上传 ${localParts.size} 个分片与清单")
                val deletes = tombstones.activeDeleteCount
                if (deletes > 0) append("（含 $deletes 条删除记录）")
                appendDeletionSettlement(deletionConflicts.size, autoRestored, recoveredSources.size)
            },
            uploadedFiles = localParts.size,
            propagatedDeletions = propagated,
            totalFiles = localParts.size,
            stats = deletionStats(deletionConflicts),
        )
    }

    private suspend fun pushLocal(
        localText: String,
        localData: BackupData,
        localParts: Map<String, ByteArray>,
        localHashes: Map<String, String>,
        remoteHashes: Map<String, String>,
        manifestEtag: String,
        tombstones: TombstoneSet,
        localNeedsImport: Boolean,
        propagated: Int,
        deletionConflicts: List<SyncConflict> = emptyList(),
        autoRestored: Int = 0,
    ): IncrementalOutcome {
        if (localNeedsImport) {
            // 同 firstUpload：本地副本已经被墓碑裁过，云端也即将按裁剪后的结果更新，
            // 本地不跟着删就会在下一轮被当成「本地独有的书」并集回来。
            onBeforeApply(localText)
            local.importText(encode(localData))
        }

        val toUpload = localHashes.filter { (path, hash) -> remoteHashes[path] != hash }
        val toDelete = remoteHashes.keys.filter { it !in localHashes }

        for (path in toUpload.keys.sorted()) uploadPart(path, localParts.getValue(path))

        // 先写清单这个原子提交点，成功后再清孤儿分片：否则写清单 412 时会留下
        // 「清单还列着已被删掉的分片」，下一轮拉分片必然失败。
        val written = putManifest(localData, localParts, localHashes, ifMatch = manifestEtag)
        var deleted = 0
        for (path in toDelete.sorted()) {
            store.delete(path)
            deleted++
        }
        saveBaseline(written, localHashes, localData, tombstones)
        return IncrementalOutcome(
            action = SyncAction.UPLOADED,
            message = buildString {
                append("已推送本地改动：上传 ${toUpload.size} 个分片")
                if (deleted > 0) append("、清理 $deleted 个空分片")
                if (propagated > 0) append("，删除 $propagated 项")
                appendDeletionSettlement(deletionConflicts.size, autoRestored, recoveredSources.size)
                append("（共 ${localHashes.size} 片，未变化的未传输）")
            },
            uploadedFiles = toUpload.size,
            deletedFiles = deleted,
            localApplied = localNeedsImport,
            propagatedDeletions = propagated,
            totalFiles = localHashes.size,
            stats = deletionStats(deletionConflicts),
        )
    }

    private suspend fun pullRemote(
        localText: String,
        localData: BackupData,
        remoteData: BackupData,
        manifestEtag: String,
        manifestHash: String,
        remoteHashes: Map<String, String>,
        downloaded: Int,
        decisions: Map<String, ConflictDecision>,
        tombstones: TombstoneSet,
        propagated: Int,
        deletionConflicts: List<SyncConflict> = emptyList(),
        autoRestored: Int = 0,
    ): IncrementalOutcome {
        shrinkGuard(localData, remoteData)
        // L2-1：整库覆盖前先把用户选过「保留本地」的字段钉回去。
        // 只影响那几个字段，其余一律以云端为准 —— 这条路径的语义仍然是「接受远端」。
        val target = BackupMerger.applyPinnedLocal(localData, remoteData, decisions)
        onBeforeApply(localText)
        local.importText(encode(target))

        // 落库后重新导出并重算哈希，而不是「假定等于远端」：
        // importText 会重建主键，schema 也可能从 2 升到 3，导出字节与远端并非必然一致。
        // 若不一致就立刻回写差异，否则下一次同步会判定「本地变了」再白传一遍。
        val appliedData = decodeLocal(local.exportText())
        val appliedParts = BackupLayout.split(appliedData, tombstones)
        val appliedHashes = BackupLayout.hashes(appliedParts)

        // 云端有、落库后却没有的片，说明这次导入不完整 —— 绝不能回写（回写会删掉云端数据）。
        // 墓碑片例外：它是同步元数据，本地墓碑为空时不该被写出来；
        // 云端多出来的那一份会在下面的 pushLocal 里被当作多余分片清掉。
        val missing = remoteHashes.keys.filter {
            it !in appliedHashes && it != BackupLayout.TOMBSTONES
        }
        if (missing.isNotEmpty()) {
            throw SyncFormatException("本地导入后缺少分片 $missing，已停止回写以保护云端数据")
        }

        if (appliedHashes == remoteHashes) {
            saveBaseline(
                ManifestWrite(manifestEtag, manifestHash),
                remoteHashes, appliedData, tombstones,
            )
            return IncrementalOutcome(
                action = SyncAction.PULLED,
                message = buildString {
                    append("已拉取云端改动：下载 $downloaded 个分片（共 ${remoteHashes.size} 片）")
                    if (propagated > 0) append("，删除 $propagated 项")
                    appendDeletionSettlement(deletionConflicts.size, autoRestored, recoveredSources.size)
                },
                downloadedFiles = downloaded,
                localApplied = true,
                propagatedDeletions = propagated,
                totalFiles = remoteHashes.size,
                stats = deletionStats(deletionConflicts),
            )
        }

        val pushed = pushLocal(
            localText, appliedData, appliedParts, appliedHashes, remoteHashes, manifestEtag,
            tombstones = tombstones,
            localNeedsImport = false,
            propagated = propagated,
            deletionConflicts = deletionConflicts,
            autoRestored = autoRestored,
        )
        return pushed.copy(
            action = SyncAction.PULLED,
            downloadedFiles = downloaded,
            localApplied = true,
            message = buildString {
                append("已拉取云端改动：下载 $downloaded 片，导入后回写 ${pushed.uploadedFiles} 片以对齐")
                if (propagated > 0) append("，删除 $propagated 项")
                appendDeletionSettlement(deletionConflicts.size, autoRestored, recoveredSources.size)
            },
        )
    }

    private suspend fun mergeAndPush(
        localText: String,
        localData: BackupData,
        localHashes: Map<String, String>,
        remoteData: BackupData,
        remoteHashes: Map<String, String>,
        manifestEtag: String?,
        downloaded: Int,
        decisions: Map<String, ConflictDecision> = emptyMap(),
        knownTombstones: TombstoneSet = TombstoneSet.EMPTY,
        propagated: Int = 0,
        deletionConflicts: List<SyncConflict> = emptyList(),
        autoRestored: Int = 0,
        /**
         * 本轮墓碑把本地副本裁过（书/书源已被判死，但磁盘上还在）。
         *
         * 这种情况分片哈希看起来「和云端一样」（因为裁完的分片就是云端那份），
         * 但本地库其实没被改过。只看哈希会得出「无需导入」，于是本机留着该删的书。
         */
        localNeedsImport: Boolean = false,
    ): IncrementalOutcome {
        // 裁决只影响「取哪一方的值」，不影响并集：合并仍然把两端独有的书和进度都收进来。
        // 被墓碑压制的实体已经在上游被裁掉了，所以并集不会把删除撤销回来。
        val mergedResult = BackupMerger.merge(localData, remoteData, decisions)
        val merged = mergedResult.first
        // 删除冲突与书名/书源分歧来自不同阶段（前者在同步引擎前置判断，后者在合并器里），
        // 但都要进冲突页，所以在这里并到同一份 stats 上，保持「一处展示」的口径。
        val stats = if (deletionConflicts.isEmpty()) {
            mergedResult.second
        } else {
            mergedResult.second.copy(
                conflicts = mergedResult.second.conflicts + deletionConflicts.map { it.summary },
                conflictDetails = mergedResult.second.conflictDetails + deletionConflicts,
            )
        }
        var finalParts = BackupLayout.split(merged, knownTombstones)
        var finalHashes = BackupLayout.hashes(finalParts)
        var finalData = merged

        val localApplied = localNeedsImport || finalHashes != localHashes
        if (localApplied) {
            onBeforeApply(localText)
            local.importText(encode(merged))
            // 导入会重建主键（Room 自增 id 不再是导出的那几个）：以「导入后真实导出的分片」为准。
            // 否则清单里记的哈希和本地永远对不上，下一轮又会判成有改动，白传一遍。
            finalData = decodeLocal(local.exportText())
            finalParts = BackupLayout.split(finalData, knownTombstones)
            finalHashes = BackupLayout.hashes(finalParts)
        }

        val toUpload = finalHashes.filter { (path, hash) -> remoteHashes[path] != hash }
        val toDelete = remoteHashes.keys.filter { it !in finalHashes }
        for (path in toUpload.keys.sorted()) uploadPart(path, finalParts.getValue(path))

        // 清单是唯一的原子提交点：先写清单，**成功之后**才删旧分片。
        // 反过来做，一旦写清单 412（别的设备正并发改），云端就处于「清单还列着已被删掉的分片」
        // 的不一致状态，下一次同步会在拉分片时直接失败，连重试都过不去。
        val written = putManifest(finalData, finalParts, finalHashes, ifMatch = manifestEtag)
        var deleted = 0
        for (path in toDelete.sorted()) {
            store.delete(path)
            deleted++
        }
        saveBaseline(written, finalHashes, finalData, knownTombstones)

        val action = when {
            toUpload.isNotEmpty() && localApplied -> SyncAction.MERGED
            toUpload.isNotEmpty() -> SyncAction.UPLOADED
            localApplied -> SyncAction.PULLED
            else -> SyncAction.NO_CHANGE
        }
        return IncrementalOutcome(
            action = action,
            message = buildString {
                append(
                    when (action) {
                        SyncAction.MERGED -> "已合并两端改动"
                        SyncAction.UPLOADED -> "已推送本地改动"
                        SyncAction.PULLED -> "已拉取云端改动"
                        else -> "云端与本地一致"
                    },
                )
                append("：上传 ${toUpload.size} 片、下载 $downloaded 片")
                if (deleted > 0) append("、清理 $deleted 个空分片")
                if (propagated > 0) append("，删除 $propagated 项")
                if (stats.resolvedConflicts > 0) {
                    append("，${stats.resolvedConflicts} 条分歧按你之前的选择处理")
                }
                appendDeletionSettlement(deletionConflicts.size, autoRestored, recoveredSources.size)
            },
            uploadedFiles = toUpload.size,
            downloadedFiles = downloaded,
            deletedFiles = deleted,
            stats = stats,
            localApplied = localApplied,
            propagatedDeletions = propagated,
            totalFiles = finalHashes.size,
        )
    }

    // ---------- L2-4：删除 vs 进度的结果口径 ----------

    /**
     * 结果文案里补一句删除裁决的处置情况。
     *
     * 有意把「保留」和「待确认」分开说：前者是本机主动没删，后者是还需要用户点头 ——
     * 混成一句「N 项删除」会让用户以为书已经没了。
     */
    private fun StringBuilder.appendDeletionSettlement(pending: Int, restored: Int, sources: Int = 0) {
        if (restored > 0) append("，按上次选择保留 $restored 本仍在读的书")
        if (sources > 0) append("，本机重新加回的 $sources 个书源已撤销删除记录")
        if (pending > 0) append("，$pending 条删除与本机进度冲突待确认")
    }

    /** 删除冲突同样进 [MergeStats]，交给结果页与冲突页统一展示。 */
    private fun deletionStats(conflicts: List<SyncConflict>): MergeStats =
        if (conflicts.isEmpty()) {
            MergeStats()
        } else {
            MergeStats(
                conflicts = conflicts.map { it.summary },
                conflictDetails = conflicts,
            )
        }

    // ---------- L2-3：删除检测 ----------

    /**
     * 差分：上次同步时还有、这次本地没有的实体 = 本机删掉的。
     *
     * 只在基线带过键集时才做。老基线（L2-2 及以前）没有键集，这一轮如果按
     * 「空集合 = 全都删了」处理，升级后的第一次同步就会清空云端书架 ——
     * 这是这条链路里最危险的一步，所以宁可少传播一轮。
     */
    private fun detectLocalDeletions(
        rawLocalData: BackupData,
        baseline: IncrementalBaseline,
        now: Long,
    ): TombstoneSet {
        if (!baseline.entityKeysKnown) return TombstoneSet.EMPTY
        val device = deviceId()
        val deletedBooks = TombstoneDiff.detectBooks(baseline.bookKeys, rawLocalData.books, now, device)
        val deletedSources = TombstoneDiff.detectSources(
            baseline.sourceKeys,
            rawLocalData.sources.map { it.url },
            now,
            device,
        )
        if (deletedBooks.isEmpty() && deletedSources.isEmpty()) return TombstoneSet.EMPTY

        // 熔断：减少量异常时整轮中止。本地数据一个字节都没动，云端更没动。
        TombstoneDiff.guardMessage(baseline.bookKeys.size, deletedBooks.size)?.let {
            throw WebDavException(it)
        }
        TombstoneDiff.guardMessage(baseline.sourceKeys.size, deletedSources.size)?.let {
            throw WebDavException(it)
        }
        return TombstoneSet.of(deletedBooks + deletedSources)
    }

    /**
     * 保存基线，连同「这一轮同步成功后库里有哪些实体」。
     *
     * 键集必须跟着 [files] 一起在**同一个提交点**落盘：如果只存了分片哈希、键集晚一步写，
     * 上一轮的删除就会被差分重复检出（墓碑幂等，不会出错），但反过来漏写就会永久丢一次删除。
     */
    private fun saveBaseline(
        written: ManifestWrite,
        hashes: Map<String, String>,
        data: BackupData,
        tombstones: TombstoneSet,
    ) {
        baselineStore.save(
            IncrementalBaseline(
                manifestEtag = written.etag,
                manifestHash = written.hash,
                files = hashes,
                syncedAt = clock(),
                bookKeys = data.books.map { BackupMerger.bookKey(it) }.distinct().sorted(),
                sourceKeys = data.sources.map { it.url.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sorted(),
                entityKeysKnown = true,
            ),
        )
    }

    // ---------- 远端组装 ----------

    /**
     * 按清单把远端拼成一份整库。
     *
     * 这里的**复用判据**是「只传差异」的另一半：
     * 若某分片在上次同步后远端没变、且本地这份内容与远端一致，就直接用本地的字节，
     * 不下载。于是「只改了 1 本书」的场景只需要下载 1 片，其余 19 片全部本地复用。
     *
     * @param forceDownloadAll 基线为空（首次见到 v2 布局）时无法判断复用，只能全下。
     */
    private fun assembleRemote(
        localParts: Map<String, ByteArray>,
        remoteHashes: Map<String, String>,
        baselineFiles: Map<String, String>,
        forceDownloadAll: Boolean,
    ): Pair<BackupLayout.Assembled, Int> {
        val parts = LinkedHashMap<String, ByteArray>()
        var downloaded = 0

        for (path in remoteHashes.keys.sorted()) {
            val remoteHash = remoteHashes.getValue(path)
            val cached = localParts[path]
            val reusable = !forceDownloadAll &&
                cached != null &&
                baselineFiles[path] == remoteHash &&
                Sha.hex(cached) == remoteHash

            if (reusable) {
                parts[path] = cached!!
                continue
            }

            val entry = store.read(path)
            if (!entry.exists) {
                throw SyncFormatException(
                    "云端清单列出了 $path，但实际拉不到；可能有设备正在重写备份，请稍后重试",
                )
            }
            val bytes = entry.bytes!!
            if (bytes.size.toLong() > maxFileBytes) {
                throw SyncFormatException("云端分片 $path 超过大小上限 $maxFileBytes 字节")
            }
            val actual = Sha.hex(bytes)
            if (actual != remoteHash) {
                // 清单与内容不一致：绝不落库。常见原因是另一台设备正在逐片上传。
                throw SyncFormatException(
                    "云端分片 $path 内容与清单不一致（清单 $remoteHash / 实际 $actual），已中止同步",
                )
            }
            parts[path] = bytes
            downloaded++
        }

        return BackupLayout.assembleWith(parts) to downloaded
    }

    // ---------- 写入与校验 ----------

    private fun uploadPart(path: String, bytes: ByteArray) {
        if (bytes.size.toLong() > maxFileBytes) {
            throw SyncFormatException("分片 $path 超过大小上限 $maxFileBytes 字节")
        }
        when (val result = store.write(path, bytes)) {
            is PutResult.Ok -> Unit
            PutResult.PreconditionFailed -> throw PreconditionConflict()
            is PutResult.Failed -> throw WebDavException(result.message)
        }
    }

    private data class ManifestWrite(val etag: String, val hash: String)

    private fun putManifest(
        data: BackupData,
        parts: Map<String, ByteArray>,
        hashes: Map<String, String>,
        ifMatch: String?,
    ): ManifestWrite {
        val manifest = BackupManifest(
            app = BackupLayout.APP_NAME,
            format = BackupLayout.FORMAT,
            schema = data.schema.coerceAtMost(BackupMerger.SUPPORTED_SCHEMA),
            books = data.books.size,
            generatedAt = clock(),
            files = hashes.entries.sortedBy { it.key }.map {
                BackupManifestFile(
                    path = it.key,
                    sha256 = it.value,
                    size = parts.getValue(it.key).size.toLong(),
                )
            },
        )
        val bytes = BackupManifestCodec.encode(manifest)
        val result = store.write(
            path = BackupLayout.MANIFEST,
            bytes = bytes,
            ifMatch = ifMatch,
            createOnly = ifMatch == null,
        )
        return when (result) {
            is PutResult.Ok -> ManifestWrite(result.etag.orEmpty(), Sha.hex(bytes))
            PutResult.PreconditionFailed -> throw PreconditionConflict()
            is PutResult.Failed -> throw WebDavException(result.message)
        }
    }

    /**
     * 误删熔断：只在「远端即将覆盖本地」时调用。
     *
     * 触发条件与拾页一致 —— 远端一本书都没有，或减少量超过 `max(10, 本地书数/2)`。
     * 触发后直接抛错，本地一个字节都不动；提示用户人工确认云端是否有问题。
     *
     * L2-3 之后这里比的是**墓碑裁剪后**的两端：合法的删除传播（A 删了 60 本，
     * B 也收到墓碑）在裁剪后两边都是 40 本，减少量为 0，不会被误判成事故。
     * 只有「云端莫名其妙少了一批、而且没有任何墓碑解释」才会在这里被拦下。
     */
    private fun shrinkGuard(localData: BackupData, remoteData: BackupData) {
        val localBooks = localData.books.size
        val remoteBooks = remoteData.books.size
        if (localBooks == 0) return
        if (remoteBooks == 0) {
            throw WebDavException(
                "云端备份里一本书都没有，而本地有 $localBooks 本，已中止同步以保护本地数据。" +
                    "若确认云端确实清空过，可先在网盘里删除 manifest.json 再重试（会走完整上传）",
            )
        }
        val removed = localBooks - remoteBooks
        val limit = maxOf(SHRINK_MIN_BOOKS, localBooks / 2)
        if (removed > limit) {
            throw WebDavException(
                "云端书数从 $localBooks 降到 $remoteBooks，超过安全阈值 $limit，疑似云端被清空或串库，已中止同步。" +
                    "确认无误可先删除网盘上的 manifest.json 再重试",
            )
        }
    }

    // ---------- 编解码 ----------

    private fun decodeLocal(text: String): BackupData {
        if (text.isBlank()) {
            throw SyncFormatException("本地导出为空，已中止同步以免清空云端")
        }
        return try {
            json.decodeFromString(BackupData.serializer(), text)
        } catch (e: Exception) {
            throw SyncFormatException("本地导出无法解析：${e.message}")
        }
    }

    private fun encode(data: BackupData): String =
        json.encodeToString(BackupData.serializer(), data)

    companion object {
        /**
         * 解析云端旧版整库文件 `lanread-backup.json`。
         *
         * 同步主流程与「手动并入旧备份」共用同一套校验：app 必须是澜阅、schema 不能高于本机。
         * 放宽任何一条，都可能把网盘根目录里别人的 JSON 当成备份导进本地书架。
         */
        internal fun decodeLegacy(bytes: ByteArray): BackupData {
            val data = try {
                DEFAULT_JSON.decodeFromString(BackupData.serializer(), String(bytes, Charsets.UTF_8))
            } catch (e: Exception) {
                throw SyncFormatException("云端旧版备份 ${BackupLayout.LEGACY} 无法解析：${e.message}")
            }
            if (data.app != BackupLayout.APP_NAME) {
                throw SyncFormatException("云端 ${BackupLayout.LEGACY} 不是澜阅备份（app=${data.app}）")
            }
            if (data.schema > BackupMerger.SUPPORTED_SCHEMA) {
                throw UnsupportedSchemaException(data.schema, BackupMerger.SUPPORTED_SCHEMA)
            }
            return data
        }
        /** 单个分片上限：正常一片几百 KB，64MB 已经远大于任何合理值。 */
        const val MAX_FILE_BYTES = 64L * 1024 * 1024

        /** 熔断下限：书少的时候不能因为「删了 5 本」就报警。 */
        private const val SHRINK_MIN_BOOKS = 10

        /** 与 `BackupRepository` 的解码口径保持一致：宽容未知字段，输出可读 JSON。 */
        private val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }
    }
}
