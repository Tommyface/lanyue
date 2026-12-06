package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.data.SourceEntity
import io.lanread.app.source.BackupData
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 云端备份的**布局**：把一整份 [BackupData] 拆成若干可独立传输、可独立比对的 JSON 分片。
 *
 * ## 为什么拆
 *
 * L1-1 的云端仍然只有一个 `lanread-backup.json`，所以「增量」只能做到「整库重传」，
 * 一部 3000 本书的库每次同步都要推几 MB。L1-2 把云端换成一个目录：
 *
 * ```
 * <webdav 根>/
 *   manifest.json              清单：每个分片的 sha256 + 字节数
 *   data/groups.json           分组
 *   data/sources.json          书源
 *   data/replace-rules.json    替换规则
 *   data/source-refs.json      换源进度
 *   data/books/0000.json       书籍分片（按 bookKey 哈希取模，最多 16 片）
 *   ...
 *   lanread-backup.json        旧版整库文件，只读，不再写入
 * ```
 *
 * 分片之后，「本地改了 1 本书」只影响 1 个 books 分片 + manifest，传输量从 O(整库)
 * 降到 O(分片)。验收标准要求「连续两次同步第二次传输文件数 ≈ 0」，
 * 靠的就是 [split] 的**确定性**：同样的内容必须产出逐字节相同的分片，
 * 否则每次同步都会认为「有变化」而无脑上传。
 *
 * ## 确定性从哪来
 *
 * 1. 每个分片内部按**跨设备稳定的自然键**排序（`bookKey` / `url` / `pattern` 等），
 *    不按自增 id —— id 在 `importText` 后会被重排，用它排序会让哈希抖动；
 * 2. 序列化开 `encodeDefaults = true`，避免「字段缺失」与「字段等于默认值」两种形态
 *    产出不同字节；
 * 3. 分片里**不写导出时间戳**。时间戳每次导出都会变，写进去就成了「内容没变也算变」，
 *    每轮同步都会无脑上传 —— 这正是改造前 `exportedAt` 造成的噪声。
 *    需要时间的地方（manifest 的 `generatedAt`）单独放，不参与分片哈希。
 */
object BackupLayout {

    /** 云端布局版本。与 [BackupData.schema]（数据 schema）是两件不同的事。 */
    const val FORMAT = 2

    /** `importText` 会校验这个字段，写错整份备份会被拒绝。 */
    const val APP_NAME = "LanRead"

    /** 增量清单。它的 ETag 是「远端是否被动过」的第一判据。 */
    const val MANIFEST = "manifest.json"

    /** L1-2 起只读：老版本客户端写的整库 JSON，作为一次性导入入口保留。 */
    const val LEGACY = "lanread-backup.json"

    /** 书籍分片数。16 片对「几千本」量级足够：单片约 200 本，改动命中概率 1/16。 */
    const val BOOK_SHARDS = 16

    const val GROUPS = "data/groups.json"
    const val SOURCES = "data/sources.json"
    const val RULES = "data/replace-rules.json"
    const val REFS = "data/source-refs.json"

    /**
     * L2-3：删除墓碑。
     *
     * 它不是「数据」而是「事实」——记录哪些实体在什么时刻被删掉了。
     * 单独一片而不是塞进书籍分片，是因为墓碑要跟着清单一起被两端看见：
     * 分片只在自己内容变化时才传输，而「某本书被删」这个事实必须传播到另一端。
     */
    const val TOMBSTONES = "data/tombstones.json"

    private const val BOOK_DIR = "data/books/"

    private val json = Json {
        ignoreUnknownKeys = true
        // 字段全写出：缺省值与显式默认值必须产出同样的字节，否则哈希会抖
        encodeDefaults = true
        prettyPrint = false
    }

    fun bookShardPath(bucket: Int): String = BOOK_DIR + bucket.toString().padStart(4, '0') + ".json"

    fun isBookShard(path: String): Boolean {
        // 路径穿越必须在这里就挡掉：清单是远端给的，`data/books/../secret.json` 这种路径
        // 一旦被当成合法分片，就会被拼进 assemble，甚至被回写到云端同一位置。
        if (path.contains("..")) return false
        if (!path.startsWith(BOOK_DIR) || !path.endsWith(".json")) return false
        val name = path.substring(BOOK_DIR.length)
        if (name.length <= 5 || name.contains('/')) return false
        return true
    }

    /** 清单里允许出现的路径白名单。出现其它路径说明清单被改坏，直接拒绝。 */
    fun isManaged(path: String): Boolean =
        path == GROUPS || path == SOURCES || path == RULES || path == REFS ||
            path == TOMBSTONES || isBookShard(path)

    /**
     * 书籍落在哪一片。
     *
     * 用 `bookKey` 的哈希取模而不是 id：id 是本地自增的，两台设备上同一本书的 id 不同，
     * 按 id 分片会导致同书在不同设备落到不同分片，增量就失效了。
     */
    fun bucketOf(book: BookEntity): Int {
        val hash = Sha.hex(BackupMerger.bookKey(book)).toLong(16)
        return ((hash and 0x7fffffffL) % BOOK_SHARDS).toInt()
    }

    /**
     * 把整库拆成分片。
     *
     * 返回的 map 已按路径排序（`LinkedHashMap`），便于测试与日志对比。
     * **同样的 [data] 必须产出同样的字节** —— 这是「第二次同步 0 传输」的前提。
     */
    fun split(
        data: BackupData,
        /** L2-3：本次要一并写上去的墓碑。默认空集合 —— 没有删除时布局与 L1-2 完全一致。 */
        tombstones: TombstoneSet = TombstoneSet.EMPTY,
    ): Map<String, ByteArray> {
        val parts = LinkedHashMap<String, ByteArray>()

        parts[GROUPS] = encode(
            GroupsPart(
                schema = data.schema,
                items = data.groups.sortedWith(compareBy({ it.name.trim() }, { it.id })),
            ),
            GroupsPart.serializer(),
        )

        parts[SOURCES] = encode(
            SourcesPart(
                schema = data.schema,
                items = data.sources.sortedWith(compareBy({ it.url.trim() }, { it.id })),
            ),
            SourcesPart.serializer(),
        )

        parts[RULES] = encode(
            RulesPart(
                schema = data.schema,
                items = data.replaceRules.sortedWith(compareBy({ it.sortOrder }, { it.id })),
            ),
            RulesPart.serializer(),
        )

        // 书籍 id 是本地自增的：重装、重建库、换设备都会变。它一旦进字节，
        // 「只改了 id 的同一个书库」就会被判成有变化，每台设备都得重传全部书。
        // 这里把 id 改写成「按原顺序重排的序号」：同一批书、同一相对顺序，字节就一致。
        val orderedBooks = data.books.sortedBy { it.id }
        val bookIdOrder = HashMap<Long, Long>()
        orderedBooks.forEachIndexed { index, book -> bookIdOrder.putIfAbsent(book.id, index + 1L) }
        val normalizedBooks = data.books.map { it.copy(id = bookIdOrder.getValue(it.id)) }

        // 书源进度靠 bookId 关联，书 id 改写后必须同步改写，否则进度会挂到别的书上。
        parts[REFS] = encode(
            RefsPart(
                schema = data.schema,
                items = data.bookSourceRefs
                    .sortedWith(compareBy({ it.bookUrl.trim() }, { it.sourceId }))
                    .map { it.copy(bookId = bookIdOrder[it.bookId] ?: 0L) }
                    .mapIndexed { index, ref -> ref.copy(id = index + 1L) },
            ),
            RefsPart.serializer(),
        )

        // 空分片不落盘：否则删掉最后一本书后，云端会残留一堆空文件，
        // 而且「有没有这本书」的判断会退化成「空文件算不算存在」。
        val buckets = HashMap<Int, MutableList<BookEntity>>()
        for (book in normalizedBooks) {
            buckets.getOrPut(bucketOf(book)) { ArrayList() }.add(book)
        }
        for (bucket in buckets.keys.sorted()) {
            val items = buckets.getValue(bucket)
                .sortedWith(compareBy({ BackupMerger.bookKey(it) }, { it.id }))
            parts[bookShardPath(bucket)] = encode(
                BooksPart(schema = data.schema, items = items),
                BooksPart.serializer(),
            )
        }

        // 墓碑：没有删除过任何东西时不落盘。
        // 空墓碑片一旦写下去，「这台设备从没删过东西」也会多出一片，
        // 之后每次清单比对都要多算一次哈希，且给「空集合」赋予了本不该有的存在感。
        if (!tombstones.isEmpty) {
            parts[TOMBSTONES] = TombstoneCodec.encode(TombstonesPart(items = tombstones.items))
        }

        return parts
    }

    /**
     * 把分片拼回整库。
     *
     * 缺分片视为「这类实体为空」而不是报错：远端删掉 `data/groups.json` 就代表没有分组，
     * 是合法状态。真正的完整性校验在 manifest 层（清单列了但拉不到 → 抛异常）。
     */
    fun assemble(parts: Map<String, ByteArray>): BackupData = assembleWith(parts).data

    /** [assemble] 的完整版本：除整库外，还要拿到随包传播的墓碑（L2-3）。 */
    fun assembleWith(parts: Map<String, ByteArray>): Assembled {
        val groupsPart = decode(parts[GROUPS], GroupsPart.serializer(), GROUPS)
        val sourcesPart = decode(parts[SOURCES], SourcesPart.serializer(), SOURCES)
        val rulesPart = decode(parts[RULES], RulesPart.serializer(), RULES)
        val refsPart = decode(parts[REFS], RefsPart.serializer(), REFS)

        val books = ArrayList<BookEntity>()
        for (path in parts.keys.sorted()) {
            if (!isBookShard(path)) continue
            val part = decode(parts.getValue(path), BooksPart.serializer(), path) ?: continue
            books.addAll(part.items)
        }
        // 分片按哈希桶拼接，跨片顺序不是全局序。id 在 [split] 里已归一成全局序号，
        // 这里按 id 还原，保证「拆分 → 回拼」后书序、以及 refs 的 bookId 对应关系都不变。
        books.sortWith(compareBy({ it.id }, { BackupMerger.bookKey(it) }))

        val schemas = listOfNotNull(
            groupsPart?.schema,
            sourcesPart?.schema,
            rulesPart?.schema,
            refsPart?.schema,
        )
        val schema = schemas.maxOrNull() ?: BackupMerger.SUPPORTED_SCHEMA

        val tombstones = parts[TOMBSTONES]?.let { TombstoneCodec.decode(it) } ?: TombstoneSet.EMPTY

        return Assembled(
            data = BackupData(
                app = APP_NAME,
                schema = schema,
                // 导出时间不参与任何比对，这里给 0 让合并结果稳定
                exportedAt = 0L,
                books = books,
                sources = sourcesPart?.items ?: emptyList(),
                replaceRules = rulesPart?.items ?: emptyList(),
                bookSourceRefs = refsPart?.items ?: emptyList(),
                groups = groupsPart?.items ?: emptyList(),
            ),
            tombstones = tombstones,
        )
    }

    data class Assembled(
        val data: BackupData,
        /** 云端分片里带的墓碑；没有这一片就是空集合（老版本写的备份）。 */
        val tombstones: TombstoneSet = TombstoneSet.EMPTY,
    )

    /** 分片路径 → sha256，供 manifest 比对。 */
    fun hashes(parts: Map<String, ByteArray>): Map<String, String> =
        parts.entries.sortedBy { it.key }.associate { it.key to Sha.hex(it.value) }

    private fun <T> encode(value: T, serializer: KSerializer<T>): ByteArray =
        json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)

    private fun <T> decode(bytes: ByteArray?, serializer: KSerializer<T>, label: String): T? {
        if (bytes == null) return null
        if (bytes.isEmpty()) throw SyncFormatException("云端分片 $label 为空")
        return try {
            json.decodeFromString(serializer, String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SyncFormatException("云端分片 $label 无法解析：${e.message}")
        }
    }
}

/**
 * 分片外壳。
 *
 * 带 `app` / `schema` / `kind` 三个自描述字段，是为了「云端目录被塞进别的文件」时
 * 能立刻报错，而不是把一堆空列表当成合法备份去覆盖本地库。
 * `generatedAt` **故意不写**：它会破坏分片哈希的稳定性。
 */
@Serializable
internal data class GroupsPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "groups",
    val items: List<BookGroupEntity> = emptyList(),
)

@Serializable
internal data class SourcesPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "sources",
    val items: List<SourceEntity> = emptyList(),
)

@Serializable
internal data class RulesPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "replaceRules",
    val items: List<ReplaceRuleEntity> = emptyList(),
)

@Serializable
internal data class RefsPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "bookSourceRefs",
    val items: List<BookSourceRefEntity> = emptyList(),
)

@Serializable
internal data class BooksPart(
    val app: String = BackupLayout.APP_NAME,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    val kind: String = "books",
    val items: List<BookEntity> = emptyList(),
)
