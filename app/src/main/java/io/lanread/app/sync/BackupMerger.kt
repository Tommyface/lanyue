package io.lanread.app.sync

import io.lanread.app.source.BackupData
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.data.SourceEntity

/** 远端备份的 schema 高于本机支持版本时抛出，绝不做「降级合并」。 */
class UnsupportedSchemaException(val remoteSchema: Int, val supported: Int) :
    IllegalStateException("远端备份 schema=$remoteSchema 高于本机支持的 $supported，请先升级澜阅")

/** 合并结果的统计，给同步结果 UI 用（L1-4 直接消费这些数字）。 */
data class MergeStats(
    val booksFromRemote: Int = 0,
    val progressAdvanced: Int = 0,
    val sourcesFromRemote: Int = 0,
    val groupsFromRemote: Int = 0,
    val rulesFromRemote: Int = 0,
    val refsUpdated: Int = 0,
    val conflicts: List<String> = emptyList(),
    /** L1-4：与 [conflicts] 一一对应的结构化冲突（含两端原始记录），供结果 UI 展示与落盘副本。 */
    val conflictDetails: List<SyncConflict> = emptyList(),
    /**
     * L2-1：本轮按用户已保存的裁决**自动消化**掉的分歧条数。
     *
     * 它不进 [conflicts]，也不进 [conflictDetails] —— 已经有人做过主的冲突不该再报一次，
     * 否则冲突页会永远挂着已经处理过的条目。这里单独计数，只为让结果卡能说清
     * 「这轮有几条是按你上次的选择处理的」。
     */
    val resolvedConflicts: Int = 0,
) {
    val changed: Boolean
        get() = booksFromRemote > 0 || progressAdvanced > 0 || sourcesFromRemote > 0 ||
            groupsFromRemote > 0 || rulesFromRemote > 0 || refsUpdated > 0
}

/**
 * 备份内容的实体级合并。
 *
 * ## 为什么不是照搬拾页的文件级三方对账
 *
 * 拾页的 `Sync.kt` 之所以是「按文件对账」，是因为它的库天然是文件树（一本书一个 md）。
 * 澜阅的库是 Room，云端只有一份整库 JSON，所以文件级对账只能退化成一个文件、
 * 一个 ETag —— 那就只剩下「谁后写谁赢」，正是评估报告里点名的静默覆盖风险。
 *
 * 因此 L1-1 的移植点不在「文件遍历」，而在拾页那套**三方判据 + 冲突不静默**的思路，
 * 落到澜阅就是本类：把两份整库 JSON 当两个版本做实体级合并（CRDT 里最朴素的
 * per-record last-writer-wins + 并集），再配 [WebDavClient] 的 If-Match 拦住并发写。
 *
 * ## 合并规则（每条都在测试里锁死）
 *
 * | 实体 | 判重键 | 冲突时取值 |
 * | --- | --- | --- |
 * | 分组 `groups` | 名称（trim） | 并集，`sortOrder` 取较小 |
 * | 书籍 `books` | `type + uri`；uri 为空时 `title + author` | 整条记录按 `lastReadAt` 取较新；`addedAt` 始终取较早 |
 * | 书源 `sources` | `url` | 以本地为准，仅用远端补本地空字段；`enabled` 保留本地 |
 * | 替换规则 `replaceRules` | `pattern + scope + replacement` | 并集去重 |
 * | 换源进度 `bookSourceRefs` | `bookUrl` | `lastChapterIndex` 取较大 |
 *
 * 书籍用 `lastReadAt` 而不是「较新导出时间」判定：cross-device 的时间戳都来自各自设备，
 * 但 `lastReadAt` 是用户行为发生时刻，语义上唯一可比。同 key 且 `lastReadAt` 相同时，
 * 才退化为比较章节号（章节号只能前进，比较是安全的）。
 *
 * ## id 空间
 *
 * 两边 JSON 的自增 id 互不相干，不能直接混用。合并时把远端独有实体重编到本地 id 之上，
 * 保证 `bookSourceRefs.bookId/sourceId` 与输出里的 books/sources 自洽 ——
 * [io.lanread.app.source.BackupRepository.importText] 落库时会按顺序重新生成 id 并 remap 引用。
 */
object BackupMerger {

    /** 当前代码能理解的最高备份 schema，与 [BackupData.schema] 默认值保持一致。 */
    const val SUPPORTED_SCHEMA = 3

    /** 与 [BackupData.app] 的默认值保持一致，importText 会校验这个字段。 */
    private const val APP_NAME = "LanRead"

    /**
     * 冲突副本用的 JSON：只为「人能看懂」，不参与任何哈希与比较，
     * 所以可以放心 prettyPrint，不必担心格式差异导致同步判定抖动。
     */
    private val conflictJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /** 单条记录序列化失败只丢副本，不影响合并本身。 */
    private fun <T> encodeRecord(serializer: SerializationStrategy<T>, value: T): String? =
        runCatching { conflictJson.encodeToString(serializer, value) }.getOrNull()

    fun merge(
        local: BackupData,
        remote: BackupData,
        /**
         * L2-1：用户已保存的裁决。为空时行为与 L1-1/L1-4 完全一致（纯默认规则）。
         *
         * 只影响**取值**，不影响**并集**：裁决不可能让一本书消失或一本书源凭空出现，
         * 最坏情况只是书名/书源定义取哪一边不同。这是「解决冲突」能安全落地的前提。
         */
        decisions: Map<String, ConflictDecision> = emptyMap(),
    ): Pair<BackupData, MergeStats> {
        if (remote.schema > SUPPORTED_SCHEMA) {
            throw UnsupportedSchemaException(remote.schema, SUPPORTED_SCHEMA)
        }

        var booksFromRemote = 0
        var progressAdvanced = 0
        var sourcesFromRemote = 0
        var groupsFromRemote = 0
        var rulesFromRemote = 0
        var refsUpdated = 0
        var resolvedConflicts = 0
        val conflicts = ArrayList<String>()
        val conflictDetails = ArrayList<SyncConflict>()

        // ---- 1. 分组：先合并，书籍的 groupId 要靠它重映射 ----
        var nextGroupId = (local.groups.maxOfOrNull { it.id } ?: 0L) + 1
        val groups = ArrayList(local.groups)
        val groupIdByName = HashMap<String, Long>()
        val groupNameById = HashMap<Long, String>()
        for (g in local.groups) {
            groupIdByName[g.name.trim()] = g.id
            groupNameById[g.id] = g.name.trim()
        }
        val remoteGroupIdByName = HashMap<String, Long>()
        for (g in remote.groups) {
            remoteGroupIdByName[g.name.trim()] = g.id
            val existingId = groupIdByName[g.name.trim()]
            if (existingId == null) {
                val newId = nextGroupId++
                groups.add(g.copy(id = newId))
                groupIdByName[g.name.trim()] = newId
                groupNameById[newId] = g.name.trim()
                groupsFromRemote++
            } else {
                // 同名分组已存在：保留本地 id，sortOrder 取较小值，让两端的顺序都不至于被打乱
                val index = groups.indexOfFirst { it.id == existingId }
                if (index >= 0) {
                    val old = groups[index]
                    if (g.sortOrder < old.sortOrder) {
                        groups[index] = old.copy(sortOrder = g.sortOrder)
                    }
                }
            }
        }
        // 远端分组 id → 合并后 id 的映射，供书籍 groupId 换算
        val remoteGroupToMerged = HashMap<Long, Long>()
        for (g in remote.groups) {
            remoteGroupToMerged[g.id] = groupIdByName[g.name.trim()] ?: 0L
        }

        // ---- 2. 书籍 ----
        var nextBookId = (local.books.maxOfOrNull { it.id } ?: 0L) + 1
        val books = ArrayList(local.books)
        val localBookIndexByKey = HashMap<String, Int>()
        for ((index, b) in books.withIndex()) {
            localBookIndexByKey[bookKey(b)] = index
        }
        // 合并后 bookId → 该书可用的「云端 url / uri」，供 bookSourceRefs 找书
        for (rb in remote.books) {
            val key = bookKey(rb)
            val index = localBookIndexByKey[key]
            if (index == null) {
                val newId = nextBookId++
                books.add(rb.copy(id = newId, groupId = remoteGroupToMerged[rb.groupId] ?: 0L))
                localBookIndexByKey[key] = books.size - 1
                booksFromRemote++
            } else {
                val lb = books[index]
                val localTitle = lb.title.trim()
                val remoteTitle = rb.title.trim()
                // L2-1：先看这条分歧是不是用户已经裁过、且两端值没再变过
                val titleKey = SyncConflict.bookKey(key)
                val titleChoice = if (localTitle != remoteTitle) {
                    activeChoice(decisions, titleKey, localTitle, remoteTitle)
                } else {
                    null
                }
                val merged = mergeBook(
                    local = lb,
                    remote = rb,
                    remoteGroupId = remoteGroupToMerged[rb.groupId] ?: 0L,
                    titleChoice = titleChoice,
                )
                if (merged != lb) {
                    books[index] = merged
                    if (isNewerRead(remote = rb, local = lb)) progressAdvanced++
                }
                // 同一本书（uri 相同）两端书名不同，说明有一端改过名；保留进度较新的一方，
                // 但把分歧记进 conflicts，交给 L1-4 的结果 UI 提示用户
                if (localTitle != remoteTitle) {
                    if (titleChoice != null) {
                        // 用户已经做过主：按他的选择取值，不再重复上报
                        resolvedConflicts++
                    } else {
                        val conflict = SyncConflict.bookTitle(
                            localTitle = localTitle,
                            remoteTitle = remoteTitle,
                            localRecord = encodeRecord(BookEntity.serializer(), lb),
                            remoteRecord = encodeRecord(BookEntity.serializer(), rb),
                            key = titleKey,
                        )
                        // 结构化详情与中文文案同步收集：前者给 L1-4 的「查看副本」，后者保持既有契约不变
                        conflicts.add(conflict.summary)
                        conflictDetails.add(conflict)
                    }
                }
            }
        }

        // ---- 3. 书源：以本地为准，只补空字段 ----
        var nextSourceId = (local.sources.maxOfOrNull { it.id } ?: 0L) + 1
        val sources = ArrayList(local.sources)
        val sourceIdByUrl = HashMap<String, Long>()
        for (s in local.sources) sourceIdByUrl[s.url.trim()] = s.id
        val remoteSourceToMerged = HashMap<Long, Long>()
        for (rs in remote.sources) {
            val url = rs.url.trim()
            val existing = sourceIdByUrl[url]
            if (existing == null) {
                val newId = nextSourceId++
                sources.add(rs.copy(id = newId))
                sourceIdByUrl[url] = newId
                remoteSourceToMerged[rs.id] = newId
                sourcesFromRemote++
            } else {
                remoteSourceToMerged[rs.id] = existing
                val index = sources.indexOfFirst { it.id == existing }
                if (index >= 0) {
                    val ls = sources[index]
                    val defKey = SyncConflict.sourceKey(url)
                    val localBody = ls.json.trim()
                    val remoteBody = rs.json.trim()
                    val differs = localBody.isNotBlank() && remoteBody.isNotBlank() && localBody != remoteBody
                    // L2-1：书源裁决只动 json 本体；name/group/enabled 仍按「本地优先、空则补」处理
                    val defChoice = if (differs) {
                        activeChoice(
                            decisions,
                            defKey,
                            ConflictFingerprint.sourceBody(localBody),
                            ConflictFingerprint.sourceBody(remoteBody),
                        )
                    } else {
                        null
                    }
                    val filled = ls.copy(
                        name = ls.name.ifBlank { rs.name },
                        group = ls.group.ifBlank { rs.group },
                        // json 是书源本体，两边不同时默认不动它，只在本地为空时采用远端
                        json = when {
                            localBody.isBlank() -> rs.json
                            defChoice == ConflictChoice.KEEP_REMOTE -> rs.json
                            else -> ls.json
                        },
                    )
                    if (filled != ls) sources[index] = filled
                    if (differs) {
                        if (defChoice != null) {
                            resolvedConflicts++
                        } else {
                            val conflict = SyncConflict.sourceDef(
                                name = ls.name.ifBlank { url },
                                localRecord = encodeRecord(SourceEntity.serializer(), ls),
                                remoteRecord = encodeRecord(SourceEntity.serializer(), rs),
                                key = defKey,
                            )
                            conflicts.add(conflict.summary)
                            conflictDetails.add(conflict)
                        }
                    }
                }
            }
        }

        // ---- 4. 替换规则：并集去重 ----
        var nextRuleId = (local.replaceRules.maxOfOrNull { it.id } ?: 0L) + 1
        val rules = ArrayList(local.replaceRules)
        val ruleKeys = HashSet<String>()
        for (r in local.replaceRules) ruleKeys.add(ruleKey(r))
        for (rr in remote.replaceRules) {
            if (ruleKeys.add(ruleKey(rr))) {
                rules.add(rr.copy(id = nextRuleId++))
                rulesFromRemote++
            }
        }

        // ---- 5. 换源进度：按 bookUrl 对齐，章节号取大 ----
        val refs = ArrayList(local.bookSourceRefs)
        val refIndexByUrl = HashMap<String, Int>()
        for ((index, r) in refs.withIndex()) refIndexByUrl[r.bookUrl.trim()] = index
        val bookIdByUri = HashMap<String, Long>()
        for (b in books) {
            if (b.uri.isNotBlank()) bookIdByUri[b.uri.trim()] = b.id
        }
        for (rr in remote.bookSourceRefs) {
            val url = rr.bookUrl.trim()
            val index = refIndexByUrl[url]
            if (index == null) {
                // 远端 ref 指向的书不在书架：与 importText 的既有行为一致，直接丢弃，
                // 否则落库时会变成指向不存在书籍的孤儿行。
                val bookId = bookIdByUri[url] ?: continue
                val sourceId = remoteSourceToMerged[rr.sourceId] ?: continue
                refs.add(rr.copy(id = 0, bookId = bookId, sourceId = sourceId))
                refIndexByUrl[url] = refs.size - 1
            } else {
                val lr = refs[index]
                if (rr.lastChapterIndex > lr.lastChapterIndex) {
                    refs[index] = lr.copy(
                        lastChapterIndex = rr.lastChapterIndex,
                        lastChapterTitle = rr.lastChapterTitle,
                        updatedAt = maxOf(lr.updatedAt, rr.updatedAt),
                    )
                    refsUpdated++
                }
            }
        }

        val merged = BackupData(
            app = APP_NAME,
            schema = SUPPORTED_SCHEMA,
            exportedAt = maxOf(local.exportedAt, remote.exportedAt),
            // 稳定排序：合并结果必须与输入顺序无关，否则每次导出哈希都变，会触发无意义上传
            books = books.sortedWith(compareBy({ it.addedAt }, { it.id })),
            sources = sources.sortedBy { it.id },
            replaceRules = rules.sortedWith(compareBy({ it.sortOrder }, { it.id })),
            bookSourceRefs = refs.sortedWith(compareBy({ it.bookId }, { it.sourceId })),
            groups = groups.sortedWith(compareBy({ it.sortOrder }, { it.id })),
        )

        return merged to MergeStats(
            booksFromRemote = booksFromRemote,
            progressAdvanced = progressAdvanced,
            sourcesFromRemote = sourcesFromRemote,
            groupsFromRemote = groupsFromRemote,
            rulesFromRemote = rulesFromRemote,
            refsUpdated = refsUpdated,
            conflicts = conflicts,
            conflictDetails = conflictDetails,
            resolvedConflicts = resolvedConflicts,
        )
    }

    /**
     * L2-1：拉取路径上的「本地已裁决」保护。
     *
     * 为什么需要它：`pullRemote` 是**远端覆盖本地**。如果用户选过「保留本地」，
     * 而云端那份还是旧名字，那么下一条「远端变了、本地没变」的同步会把本地名字直接冲掉 ——
     * 用户会看到自己刚做的选择在没有任何提示的情况下失效。
     *
     * 因此覆盖前先把 [ConflictChoice.KEEP_LOCAL] 的字段钉回本地值：仍然整库采用远端
     * （新增的书、别人改过的进度都会下来），只把用户明确表态过的那几个字段保留本地。
     *
     * 只处理「两端值与裁决时一致」的分歧；值一变就放行，交给合并路径重新报冲突。
     */
    fun applyPinnedLocal(
        local: BackupData,
        remote: BackupData,
        decisions: Map<String, ConflictDecision>,
    ): BackupData {
        if (decisions.isEmpty()) return remote
        var pinned = false

        val books = remote.books.map { rb ->
            val lb = local.books.firstOrNull { bookKey(it) == bookKey(rb) } ?: return@map rb
            val localTitle = lb.title.trim()
            val remoteTitle = rb.title.trim()
            if (localTitle == remoteTitle) return@map rb
            val choice = activeChoice(
                decisions,
                SyncConflict.bookKey(bookKey(rb)),
                localTitle,
                remoteTitle,
            )
            if (choice == ConflictChoice.KEEP_LOCAL) {
                pinned = true
                rb.copy(title = lb.title)
            } else {
                rb
            }
        }

        val sources = remote.sources.map { rs ->
            val ls = local.sources.firstOrNull { it.url.trim() == rs.url.trim() } ?: return@map rs
            val localBody = ls.json.trim()
            val remoteBody = rs.json.trim()
            if (localBody.isBlank() || remoteBody.isBlank() || localBody == remoteBody) return@map rs
            val choice = activeChoice(
                decisions,
                SyncConflict.sourceKey(rs.url),
                ConflictFingerprint.sourceBody(localBody),
                ConflictFingerprint.sourceBody(remoteBody),
            )
            if (choice == ConflictChoice.KEEP_LOCAL) {
                pinned = true
                rs.copy(
                    name = ls.name.ifBlank { rs.name },
                    group = ls.group.ifBlank { rs.group },
                    json = ls.json,
                )
            } else {
                rs
            }
        }

        if (!pinned) return remote
        return remote.copy(books = books, sources = sources)
    }

    /**
     * 取出对本条分歧仍然有效的裁决。
     *
     * 三个条件缺一不可：key 命中、两侧指纹都算得出来、指纹与保存时一致。
     * 任何一条不满足都当作「没有裁决」，让冲突照常上报 —— 宁可多问用户一次，
     * 也不能拿过期选择去覆盖数据。
     */
    private fun activeChoice(
        decisions: Map<String, ConflictDecision>,
        key: String,
        localFingerprint: String?,
        remoteFingerprint: String?,
    ): ConflictChoice? {
        if (key.isEmpty() || localFingerprint == null || remoteFingerprint == null) return null
        val decision = decisions[key] ?: return null
        return if (decision.matches(localFingerprint, remoteFingerprint)) decision.choice else null
    }

    /**
     * 规范化：排序与时间戳无关的确定性形态，用于「内容是否变化」的哈希比对。
     *
     * 直接对 [io.lanread.app.source.BackupRepository.exportText] 的原始 JSON 求哈希是不行的：
     * DAO 查询顺序在 import 前后会变（id 重新生成）、`exportedAt` 每次导出都不同，
     * 会导致「明明内容没变却被判定成本地有变更」，于是每次同步都白白上传一次。
     * 这里把 `exportedAt` 归零、并按跨设备稳定的自然键排序，消除这两类噪声。
     */
    fun canonical(data: BackupData): BackupData = data.copy(
        schema = minOf(data.schema, SUPPORTED_SCHEMA),
        exportedAt = 0L,
        books = data.books.sortedWith(compareBy({ bookKey(it) }, { it.id })),
        sources = data.sources.sortedWith(compareBy({ it.url.trim() }, { it.id })),
        replaceRules = data.replaceRules.sortedWith(compareBy({ ruleKey(it) }, { it.id })),
        bookSourceRefs = data.bookSourceRefs.sortedWith(compareBy({ it.bookUrl.trim() }, { it.sourceId })),
        groups = data.groups.sortedWith(compareBy({ it.name.trim() }, { it.id })),
    )

    private fun mergeBook(
        local: BookEntity,
        remote: BookEntity,
        remoteGroupId: Long,
        /**
         * L2-1：书名分歧的裁决。null 表示没裁过，沿用「进度较新的一方的书名」。
         *
         * 名字与进度刻意解耦：用户选「保留云端书名」时，本地进度较新就仍然保留本地进度。
         * 把两者绑在一起会让一次改名连带把阅读进度回退，属于不可接受的数据损失。
         */
        titleChoice: ConflictChoice? = null,
    ): BookEntity {
        val remoteNewer = isNewerRead(remote = remote, local = local)
        val base = if (remoteNewer) remote else local
        val other = if (remoteNewer) local else remote
        val title = when (titleChoice) {
            ConflictChoice.KEEP_LOCAL -> local.title
            ConflictChoice.KEEP_REMOTE -> remote.title
            null -> base.title
        }
        return base.copy(
            // id 始终用本地的，保证合并结果里 bookSourceRefs 的引用仍然有效
            id = local.id,
            title = title,
            // 谁先加入书架谁是原始 addedAt，避免合并后书架顺序在两端来回跳
            addedAt = minOf(local.addedAt, remote.addedAt),
            // 远端记录带的 groupId 是远端 id 空间的，必须换算后再用
            groupId = if (remoteNewer) remoteGroupId else local.groupId,
            // 空字段互相补齐，避免一端缺失元信息（封面/intro）把另一端的抹掉
            coverUrl = base.coverUrl.ifBlank { other.coverUrl },
            intro = base.intro.ifBlank { other.intro },
            sourceName = base.sourceName.ifBlank { other.sourceName },
            latestChapter = base.latestChapter.ifBlank { other.latestChapter },
        )
    }

    /**
     * 判断远端记录是否代表「更晚的阅读状态」。
     * `lastReadAt` 是用户行为时刻，跨设备可比；相等时才看章节号。
     */
    private fun isNewerRead(remote: BookEntity, local: BookEntity): Boolean {
        if (remote.lastReadAt != local.lastReadAt) return remote.lastReadAt > local.lastReadAt
        return remote.chapterIndex > local.chapterIndex
    }

    /** 书籍判重键。uri 是稳定标识（本地 SAF uri 或线上书 url），缺失时才退化为书名+作者。 */
    internal fun bookKey(b: BookEntity): String {
        val uri = b.uri.trim()
        return if (uri.isNotEmpty()) "${b.type}|$uri"
        else "${b.type}|${b.title.trim()}|${b.author.trim()}"
    }

    private fun ruleKey(r: ReplaceRuleEntity): String =
        "${r.pattern}\u0000${r.scope}\u0000${r.replacement}"
}
