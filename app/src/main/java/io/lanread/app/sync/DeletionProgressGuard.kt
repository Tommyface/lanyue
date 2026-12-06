package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import kotlinx.serialization.json.Json

/**
 * L2-4：删除与阅读进度的显式裁决。
 *
 * ## 要解决的问题
 *
 * L2-3 的墓碑是「删除胜出」：云端说这本书在 t 时刻被删，本机就照着删。
 * 但另一端完全可能在 t **之后**还在读它 —— 那样一次删除会连带把对方几小时的进度
 * 静默清掉，而且不可逆（墓碑一旦传播，对方下一轮同步也删）。
 *
 * 判定条件很窄，只处理真正的撞车：
 * ```
 * 本机有这本书 ∧ 墓碑压制它（删后没重新加过） ∧ book.lastReadAt > tombstone.deletedAt
 * ```
 * 少了任何一条都不算冲突：删除之后没读过 → 尊重删除；删除之后重新加回 → 墓碑本就该失效。
 *
 * ## 为什么「未裁决」时先保留，而不是先删
 *
 * 两个方向的不对称：先保留的最坏结果是「多留一本书，用户点一下就删」；
 * 先删的最坏结果是「进度没了，找不回来」。所以未裁决一律按保留处理，同时报一条冲突
 * 让用户确认。裁决一旦存下，下一轮就不再问（见 [ConflictDecision] 的指纹机制）。
 *
 * ## 保留是怎么实现的
 *
 * 不动 [BackupMerger]，只把这本书的墓碑翻成「恢复」（[TombstoneSet.restoreBooks]）。
 * 翻而不是删，是为了让「保留」这个决定也能同步出去（L2-5）。
 * 于是：
 * - 裁剪不会再删它，合并的并集也自然把它推回云端；
 * - 本机墓碑集合同步改写，否则下一轮云端墓碑又把它压制回来；
 * - 上传的 `data/tombstones.json` 随之少一条，云端删除被真正撤销。
 *
 * 反过来选「按云端删除」时不撤销墓碑，本轮照常裁剪，进度一起清掉 —— 这正是用户的选择。
 */
internal object DeletionProgressGuard {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** 一次命中：本机还有这本书、云端墓碑要删它，而本机在删除之后读过。 */
    data class Hit(val book: BookEntity, val tombstone: Tombstone) {
        val mergeKey: String get() = BackupMerger.bookKey(book)
        val conflictKey: String get() = SyncConflict.deletionKey(mergeKey)
        val localFingerprint: String? get() = ConflictFingerprint.progress(encodeBook())
        val remoteFingerprint: String? get() = ConflictFingerprint.deletionStamp(tombstone)

        internal fun encodeBook(): String? = encodeBook(book)
        internal fun encodeTombstone(): String? = encodeTombstone(tombstone)
    }

    /**
     * 本轮要怎么处理。
     *
     * [restored] 里的键必须从**每一次**合并后的墓碑集合里摘掉（本地墓碑 + 云端墓碑两处），
     * 否则第二轮 merge 又把云端那条并回来。
     */
    data class Plan(
        val restored: Set<String> = emptySet(),
        /** 需要用户裁决的冲突（只含未裁决的；已裁决的不再重复上报）。 */
        val conflicts: List<SyncConflict> = emptyList(),
        /** 按上次裁决「保留这本书」自动处理掉的条数。 */
        val resolvedRestored: Int = 0,
        /** 按上次裁决「按云端删除」自动处理掉的条数。 */
        val resolvedDeleted: Int = 0,
        /**
         * 用户已经确认要删、但这本书可能已经不在本机书架上的命中项。
         *
         * 引擎据此**主动补一条墓碑**：否则「本机删书 + 摘掉云端墓碑」之后，
         * 只要基线差分这一环没赶得上（升级首轮基线里还没有键集），删除就传不出去，
         * 云端那本又会被当成「本地没有、云端有」拉回来。
         */
        val confirmedDeleted: List<Hit> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = restored.isEmpty() && conflicts.isEmpty() && confirmedDeleted.isEmpty()

        /** 保留但没有对应冲突的条数（只可能是用户已裁决过的），用于结果文案。 */
        val silentRestored: Int get() = (restored.size - conflicts.size).coerceAtLeast(0)
    }

    /** 只做检出，不含裁决。单测里可直接验证判定条件。 */
    fun detect(books: List<BookEntity>, tombstones: TombstoneSet): List<Hit> =
        detect(books, tombstones, emptyMap())

    /**
     * 带裁决的检出。
     *
     * 比 [detect] 多认一种情况：用户上一次明确说了「保留这本书」，而云端现在这条删除
     * 已经不是他当时看到的那一条（删除时刻变了）。这说明对方**又删了一次** ——
     * 那是新的删除事实，不能拿旧裁决直接把这本书删掉，必须重新问。
     */
    fun detect(
        books: List<BookEntity>,
        tombstones: TombstoneSet,
        decisions: Map<String, ConflictDecision>,
    ): List<Hit> {
        if (tombstones.isEmpty) return emptyList()
        val hits = ArrayList<Hit>()
        for (book in books) {
            val mergeKey = BackupMerger.bookKey(book)
            if (mergeKey.isBlank()) continue
            // 删后又加回（addedAt 晚于删除）不属于冲突：墓碑本来就不该压制它
            if (!TombstoneRules.isBookDeleted(tombstones, book)) continue
            val stamp = tombstones.tombstoneOf(TombstoneKind.BOOK, mergeKey) ?: continue
            // 删除之后本机没再读过：尊重删除，不打扰用户。
            // 例外见下：上一次裁决是「保留」，而这次删除是一个新的删除时刻。
            val keptBefore = decisions[SyncConflict.deletionKey(mergeKey)]?.let {
                it.choice == ConflictChoice.KEEP_LOCAL &&
                    it.remoteFingerprint != ConflictFingerprint.deletionStamp(stamp)
            } == true
            if (book.lastReadAt <= stamp.deletedAt && !keptBefore) continue
            hits.add(Hit(book, stamp))
        }
        // 固定顺序：冲突列表与副本文件编号要跨轮稳定，否则用户上一轮看到的「第 2 条」会漂移
        return hits.sortedBy { it.mergeKey }
    }

    /**
     * 结合已保存的裁决，算出本轮要撤销哪些墓碑、要报哪些冲突。
     *
     * @param decisions 来自 `ConflictDecisionStore` 当前视图（key 为 [SyncConflict.deletionKey]）。
     */
    fun evaluate(
        books: List<BookEntity>,
        tombstones: TombstoneSet,
        decisions: Map<String, ConflictDecision>,
    ): Plan {
        val hits = detect(books, tombstones, decisions)
        if (hits.isEmpty()) return Plan()

        val restored = LinkedHashSet<String>()
        val conflicts = ArrayList<SyncConflict>()
        val confirmedDeleted = ArrayList<Hit>()
        var resolvedRestored = 0
        var resolvedDeleted = 0

        for (hit in hits) {
            // 指纹对不上就不认这条裁决：用户当时看到的是「读了几章」，现在读得更多了，
            // 该重新问一次（这也是 ConflictDecision 唯一想表达的语义）
            val decision = decisions[hit.conflictKey]?.takeIf {
                it.matches(hit.localFingerprint, hit.remoteFingerprint)
            }
            when (decision?.choice) {
                ConflictChoice.KEEP_LOCAL -> {
                    restored.add(hit.mergeKey)
                    resolvedRestored++
                }
                // 用户已确认删除：不撤销墓碑，本轮照常删；不再重复上报。
                // 同时记下来，让引擎补一条墓碑 —— 用户点完删除的下一轮，
                // 基线里可能已经没有这本书了，靠差分是补不回删除事实的。
                ConflictChoice.KEEP_REMOTE -> {
                    resolvedDeleted++
                    confirmedDeleted.add(hit)
                }
                null -> {
                    restored.add(hit.mergeKey)
                    conflictOf(hit)?.let { conflicts.add(it) }
                }
            }
        }
        return Plan(
            restored = restored,
            conflicts = conflicts,
            resolvedRestored = resolvedRestored,
            resolvedDeleted = resolvedDeleted,
            confirmedDeleted = confirmedDeleted,
        )
    }

    /**
     * 把命中项变成一条可裁决的冲突。
     *
     * 两侧记录任一编不出来就返回 null：没有记录就无法应用裁决，
     * 报上去只会得到一个不能点的按钮。这种情况下书仍然按「保留」处理（[Plan.restored]），
     * 数据安全优先，只是用户看不到这条提示。
     */
    fun conflictOf(hit: Hit): SyncConflict? {
        val local = hit.encodeBook() ?: return null
        val remote = hit.encodeTombstone() ?: return null
        return SyncConflict.deleteProgress(
            localTitle = hit.book.title,
            chapterIndex = hit.book.chapterIndex,
            deletedBy = hit.tombstone.label.ifBlank { hit.tombstone.device },
            localRecord = local,
            remoteRecord = remote,
            key = hit.conflictKey,
        )
    }

    internal fun encodeBook(book: BookEntity): String? =
        runCatching { json.encodeToString(BookEntity.serializer(), book) }.getOrNull()

    internal fun encodeTombstone(tombstone: Tombstone): String? =
        runCatching { json.encodeToString(Tombstone.serializer(), tombstone) }.getOrNull()
}
