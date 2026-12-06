package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 墓碑（tombstone）：一条「某实体在某时刻被删除」的记录。
 *
 * ## 为什么必须有它
 *
 * L1-2 的同步只比对「有哪些分片、分片里有哪些条目」，两端的合并是**并集**。
 * 于是在 A 设备删掉一本书之后，B 设备同步时看到的是：
 *
 * ```
 * 本地：有这本书        （因为 B 从没执行过删除）
 * 云端：这本书不在片里  （因为 A 删了）
 * → 并集 = 有 → 写回本地、写回云端 → 删除被撤销
 * ```
 *
 * 用户看到的现象就是「删了的书自己回来了」，而且是**稳定复现**的：
 * 每同步一次复活一次，因为「不在云端」和「还没同步到」在数据上根本没法区分。
 *
 * 加一条墓碑之后，这个判断就有了依据：云端明确写着「book:1|http://x 在 t 时刻被删」，
 * 另一台设备合并时先看墓碑，再决定「这本书该不该存在」。
 *
 * ## 为什么不记「整库快照差分」
 *
 * 差分（本次本地比上次少了谁）只能回答「**这一台**删了什么」，对端仍然无法区分
 * 「你删了」和「你没同步到」。墓碑是**可以随云端传播的事实**，这才是跨设备删除的前提。
 *
 * ## 为什么用 `addedAt` 而不是「有墓碑就删」
 *
 * 用户完全可能「删掉又重新加回来」。重新加回书架时 `BookEntity.addedAt` 会被刷成新值，
 * 于是 [deletedAt] < `addedAt` 就说明这是一个**删除之后的新生命**，墓碑不该再压制它。
 * 只有 `addedAt <= deletedAt`（含历史数据 `addedAt = 0`）才认为「这条记录死在墓碑之前」。
 *
 * 书源没有时间戳字段，只能按「有墓碑就删」处理；代价是「删掉书源后又加回同一个 url」
 * 在墓碑存活期内会被再删一次。用更短的 TTL（[TombstonePolicy.SOURCE_TTL_MILLIS]）
 * 和「书源删除是低频操作」来兜这个缺口。
 *
 * ## L2-5：墓碑不只是「删除」，也可以是一条「恢复」事实
 *
 * `addedAt` 方案对书够用，是因为书自己带着「出生时间」。书源没有，用户把同一个 url
 * 加回来时，本机没法证明「这是新生命」；而**只在本机删条目**的话，另一台设备手里
 * 那条删除记录照样会把书源再删一次 —— 一台设备撤销不了另一台设备的记忆。
 *
 * 所以撤销也必须成为一条**可传播的事实**：同一 `(kind, key)` 由 `deletedAt` 做 LWW，
 * 把条目原地翻成 [Tombstone.restored] = true，并让时间严格晚于原删除。
 * 这样 A 恢复、B 恢复、C 恢复都对同一条记录做覆盖，谁最后动谁留痕，且不会留下孤儿条目。
 */
@Serializable
data class Tombstone(
    /** [TombstoneKind] 里的值。用字符串而不是枚举：旧数据的未知 kind 必须能安静跳过。 */
    val kind: String,
    /** 跨设备稳定键：书用 [BackupMerger.bookKey]，书源用去空白的 url。 */
    val key: String,
    /**
     * 本条事实发生的时刻（epoch millis）。删除时为删除时间，恢复时为恢复时间。
     * 同一实体多端都有记录时取最大值 —— 最新的动作才是真相。
     */
    val deletedAt: Long,
    /** 产生墓碑的设备标识，只为排查「是谁删的」，不参与裁决。 */
    val device: String = "",
    /** 书名 / 书源名，只用于展示「已删除《xx》」；不参与任何判定。 */
    val label: String = "",
    /**
     * L2-5：这条记录是否已经翻成「恢复」。缺省 false —— 旧版本写下的墓碑解码后
     * 天然就是「删除」，不需要版本号也不需要迁移代码。
     */
    val restored: Boolean = false,
)

object TombstoneKind {
    const val BOOK = "book"
    const val SOURCE = "source"

    fun isKnown(kind: String): Boolean = kind == BOOK || kind == SOURCE
}

/**
 * 墓碑的保留与熔断参数。
 *
 * TTL 不是「越短越干净」：墓碑一旦过期，那些**长期离线**的设备再上线就会把删除过的书
 * 当成「云端没有、本地有」重新推回来。180 天覆盖了「半年没开过的平板」这种真实场景，
 * 同时把条目数压在一个可控范围（[MAX_ENTRIES]）。
 */
object TombstonePolicy {

    /** 书籍墓碑存活 180 天。 */
    const val TTL_MILLIS: Long = 180L * 24 * 60 * 60 * 1000

    /** 书源墓碑存活 30 天：书源无时间戳，无法区分「重新添加」，只能缩短压制窗口。 */
    const val SOURCE_TTL_MILLIS: Long = 30L * 24 * 60 * 60 * 1000

    /** 本地最多留多少条。超出按 deletedAt 倒序保留，先丢最老的。 */
    const val MAX_ENTRIES: Int = 2000

    /** 删除熔断下限：小书架删几本不该被拦。 */
    const val GUARD_MIN: Int = 20

    /** 删除熔断比例：消失条目超过「上次总数 / 2」视为异常。 */
    const val GUARD_DIVISOR: Int = 2

    /**
     * 一次同步允许自动传播的最大删除数。
     *
     * 拦的是最坏情况：本地数据库被清空 / 用户误点了「清空书架」/ 数据库迁移失败导致导出为空。
     * 这类事故如果直接生成 N 条墓碑，会把云端和所有设备的书**一起删掉**，且不可回滚。
     * 宁可停下来报错让用户确认，也不能「自动同步」掉一整个书架。
     */
    fun guardLimit(previousCount: Int): Int = maxOf(GUARD_MIN, previousCount / GUARD_DIVISOR)
}

/**
 * 一组墓碑。**不可变**，所有修改都返回新实例。
 *
 * 内部按 `(kind, key)` 去重并固定排序 —— 排序是为了让分片字节稳定：
 * 同样的墓碑集合必须产出逐字节相同的 `data/tombstones.json`，
 * 否则每轮同步都会把这一片当成「变了」重传（L1-2 验收标准的死穴）。
 */
class TombstoneSet private constructor(val items: List<Tombstone>) {

    private val index: Map<String, Tombstone> = items.associateBy { idOf(it.kind, it.key) }

    val isEmpty: Boolean get() = items.isEmpty()

    val size: Int get() = items.size

    fun deletedAtOf(kind: String, key: String): Long? = index[idOf(kind, key)]?.deletedAt

    fun tombstoneOf(kind: String, key: String): Tombstone? = index[idOf(kind, key)]

    /**
     * 墓碑是否压制这条实体。
     *
     * @param resurrectedAt 该实体「重新出现」的时刻（书用 `addedAt`）。
     *   实体比墓碑更晚出现 → 不压制；等于或更早 → 删除成立。
     */
    fun suppresses(kind: String, key: String, resurrectedAt: Long): Boolean {
        val t = index[idOf(kind, key)] ?: return false
        // 已翻成「恢复」的记录不再压制任何东西：它现在表达的是「这个东西该活着」。
        if (t.restored) return false
        return resurrectedAt <= t.deletedAt
    }

    /** 真正仍生效的删除记录条数（不含已恢复的），用于展示与调试。 */
    val activeDeleteCount: Int get() = items.count { !it.restored }

    fun suppresses(tombstone: Tombstone, resurrectedAt: Long): Boolean =
        suppresses(tombstone.kind, tombstone.key, resurrectedAt)

    fun add(tombstone: Tombstone): TombstoneSet = merge(of(listOf(tombstone)))

    /**
     * 并集；同一实体取 `deletedAt` 更大的那条（更晚的动作才是最新的事实）。
     * 时间完全相同时「恢复」胜出：两端时钟精度有限，同一毫秒里的一删一恢复，
     * 宁可保留内容也不能把用户的书删掉 —— 这与 [ConflictResolver] 的保守原则一致。
     */
    fun merge(other: TombstoneSet): TombstoneSet {
        if (other.isEmpty) return this
        if (isEmpty) return other
        val byId = LinkedHashMap<String, Tombstone>(items.size + other.items.size)
        for (t in items) byId[idOf(t.kind, t.key)] = t
        for (t in other.items) {
            val id = idOf(t.kind, t.key)
            val old = byId[id]
            if (old == null || newer(t, old)) byId[id] = t
        }
        return of(byId.values)
    }

    /**
     * 丢掉过期与超额条目。
     *
     * 未来时间（时钟被调快、墓碑来自时钟更快的设备）不会被丢掉：`now - deletedAt` 为负，
     * 小于 TTL。宁可多留一条，也不要因为两台设备时钟差半天就撤销一次真实删除。
     */
    fun prune(
        now: Long,
        ttlMillis: Long = TombstonePolicy.TTL_MILLIS,
        sourceTtlMillis: Long = TombstonePolicy.SOURCE_TTL_MILLIS,
        maxEntries: Int = TombstonePolicy.MAX_ENTRIES,
    ): TombstoneSet {
        if (isEmpty) return this
        val alive = items.filter { t ->
            val ttl = if (t.kind == TombstoneKind.SOURCE) sourceTtlMillis else ttlMillis
            now - t.deletedAt <= ttl
        }
        if (alive.isEmpty()) return EMPTY
        val trimmed = if (alive.size <= maxEntries) {
            alive
        } else {
            alive.sortedByDescending { it.deletedAt }.take(maxEntries)
        }
        return of(trimmed)
    }

    fun withDevice(device: String): TombstoneSet =
        if (isEmpty) this else of(items.map { if (it.device == device) it else it.copy(device = device) })

    /**
     * L2-5：把若干条删除记录翻成「恢复」（键用各自的稳定键：书是 [BackupMerger.bookKey]，
     * 书源是去空白的 url）。
     *
     * 为什么不直接删掉条目：删掉只是「本机不再压制」，云端那份删除记录还在，
     * 下一轮同步（或另一台设备）照样会把东西删回去。翻成恢复并带上时间，
     * 才能盖过原先的删除 —— 这也是跨设备撤销的唯一办法。
     *
     * 新时间取 `max(at, 原删除时间 + 1ms)`：必须严格晚于原删除，否则 LWW 会判旧值胜出
     * （两台设备时钟相差几秒很常见）。多加 1ms 不会造成可见偏差，[prune] 也容忍未来时间。
     *
     * 返回同一个实例表示没有变化，调用方据此跳过落盘，避免每轮都写文件。
     */
    fun restore(kind: String, keys: Collection<String>, at: Long, device: String = ""): TombstoneSet {
        if (isEmpty || !TombstoneKind.isKnown(kind) || keys.isEmpty()) return this
        val target = keys.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        if (target.isEmpty()) return this
        var changed = false
        val next = items.map { t ->
            if (t.kind != kind || t.key !in target || t.restored) {
                t
            } else {
                changed = true
                t.copy(
                    deletedAt = maxOf(at, t.deletedAt + 1L),
                    restored = true,
                    device = device.ifBlank { t.device },
                )
            }
        }
        return if (changed) of(next) else this
    }

    /** [restore] 的书专用入口；L2-4 的「保留这本书」也走这里。 */
    fun restoreBooks(mergeKeys: Collection<String>, at: Long, device: String = ""): TombstoneSet =
        restore(TombstoneKind.BOOK, mergeKeys, at, device)

    /** [restore] 的书源专用入口。 */
    fun restoreSources(urls: Collection<String>, at: Long, device: String = ""): TombstoneSet =
        restore(TombstoneKind.SOURCE, urls, at, device)

    override fun equals(other: Any?): Boolean =
        this === other || (other is TombstoneSet && other.items == items)

    override fun hashCode(): Int = items.hashCode()

    override fun toString(): String = "TombstoneSet(size=$size)"

    companion object {

        val EMPTY = TombstoneSet(emptyList())

        /** [a] 是否比 [b] 更新：时间更晚，或同一时刻但 [a] 是恢复。 */
        fun newer(a: Tombstone, b: Tombstone): Boolean =
            a.deletedAt > b.deletedAt || (a.deletedAt == b.deletedAt && a.restored && !b.restored)

        fun of(items: Collection<Tombstone>): TombstoneSet {
            if (items.isEmpty()) return EMPTY
            val byId = LinkedHashMap<String, Tombstone>(items.size)
            for (t in items) {
                val clean = normalize(t) ?: continue
                val id = idOf(clean.kind, clean.key)
                val old = byId[id]
                if (old == null || newer(clean, old)) byId[id] = clean
            }
            if (byId.isEmpty()) return EMPTY
            return TombstoneSet(byId.values.sortedWith(compareBy({ it.kind }, { it.key })))
        }

        /**
         * 丢掉无法判定的条目。
         *
         * `deletedAt <= 0` 必须丢：它会把所有 `addedAt = 0` 的历史书籍一起压掉，
         * 后果是「读到一个坏墓碑，整库书被删光」。宁可忽略一条脏数据。
         */
        private fun normalize(t: Tombstone): Tombstone? {
            if (!TombstoneKind.isKnown(t.kind)) return null
            val key = t.key.trim()
            if (key.isEmpty()) return null
            if (t.deletedAt <= 0L) return null
            return t.copy(key = key, device = t.device.trim(), label = t.label.trim())
        }

        private fun idOf(kind: String, key: String): String = "$kind|$key"
    }
}

/**
 * 墓碑分片的编解码。
 *
 * 与其它分片一致：不写生成时间、按 `(kind, key)` 排序，保证同样的内容产出同样的字节。
 * 解码只校验 `app`：`schema` 向前兼容（未来加了新 kind，老客户端丢掉它即可，
 * 而不是整份同步失败）。
 */
internal object TombstoneCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun encode(part: TombstonesPart): ByteArray =
        json.encodeToString(TombstonesPart.serializer(), part.copy(items = part.items.sortedWith(compareBy({ it.kind }, { it.key }))))
            .toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): TombstoneSet {
        if (bytes.isEmpty()) return TombstoneSet.EMPTY
        val part = try {
            json.decodeFromString(TombstonesPart.serializer(), String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SyncFormatException("云端墓碑分片无法解析：${e.message}")
        }
        if (part.app != BackupLayout.APP_NAME) {
            throw SyncFormatException("云端墓碑分片不属于澜阅备份（app=${part.app}）")
        }
        // 未知 kind / 空 key / 非法时间由 TombstoneSet.of 统一过滤，一条脏数据不拖垮整次同步
        return TombstoneSet.of(part.items)
    }
}

@Serializable
internal data class TombstonesPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "tombstones",
    val items: List<Tombstone> = emptyList(),
)

/** 书的墓碑键与压制判定，集中一处，避免各调用点各写一套。 */
object TombstoneRules {

    fun bookKey(book: BookEntity): String = BackupMerger.bookKey(book)

    fun sourceKey(url: String): String = url.trim()

    /**
     * 这本书是否已被墓碑删除。
     *
     * `addedAt` 是「这本书当前这具身体出生的时刻」：重新加入书架会拿到新值，
     * 因此比墓碑更晚的 `addedAt` 意味着用户已经明确要它回来。
     */
    fun isBookDeleted(tombstones: TombstoneSet, book: BookEntity): Boolean =
        tombstones.suppresses(TombstoneKind.BOOK, bookKey(book), book.addedAt)

    /** 书源没有时间戳：有墓碑即删除。 */
    fun isSourceDeleted(tombstones: TombstoneSet, url: String): Boolean {
        val key = sourceKey(url)
        if (key.isEmpty()) return false
        return tombstones.suppresses(TombstoneKind.SOURCE, key, resurrectedAt = 0L)
    }

    fun bookTombstone(book: BookEntity, deletedAt: Long, device: String = ""): Tombstone =
        Tombstone(
            kind = TombstoneKind.BOOK,
            key = bookKey(book),
            deletedAt = deletedAt,
            device = device,
            label = book.title.trim(),
        )

    fun sourceTombstone(url: String, name: String, deletedAt: Long, device: String = ""): Tombstone =
        Tombstone(
            kind = TombstoneKind.SOURCE,
            key = sourceKey(url),
            deletedAt = deletedAt,
            device = device,
            label = name.trim(),
        )
}
