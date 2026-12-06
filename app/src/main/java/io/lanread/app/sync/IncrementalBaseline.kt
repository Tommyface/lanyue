package io.lanread.app.sync

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 同步基线：从「单个文件的三个哈希」升级为「每个分片一个哈希」，
 * L2-3 起再加一份「上次同步成功时库里有哪些实体」。
 *
 * 与 L1-1 单文件时代基线（已随整库链路移除）的差别表：
 *
 * | 字段 | L1-1 | L1-2 / L2-3 |
 * | --- | --- | --- |
 * | 远端判据 | `remoteEtag` + `remoteHash`（整库） | `manifestEtag` + `manifestHash`（清单） |
 * | 本地判据 | `localHash`（整库） | `files`（path → sha256，逐片） |
 * | 能回答的问题 | 有没有变 | **具体哪几片变了**、**哪些实体被删了** |
 *
 * 逐片基线是「只传差异」的前提：没有它，就只能知道「远端变了」而无法知道变的是哪一片，
 * 于是又退回整库下载。拾页的文件级对账之所以能做到 O(改动文件) 传输，靠的也是这份
 * path→hash 表。
 *
 * `files` 只记录**上次成功同步后云端应有的分片集合**。它同时充当两个判据：
 * 1. `files[path] != 远端清单[path]` → 远端这片变了；
 * 2. `files[path] != 本地导出[path]` → 本地这片变了。
 *
 * ## 为什么要记实体键（L2-3）
 *
 * 墓碑可以把「删除」传播出去，但前提是**知道删了什么**。分片哈希只能回答
 * 「books/0003 这一片变了」，变了可能是新增、可能是删除、也可能只是改了个阅读进度，
 * 无法区分。记下上次的书键集合，才能算出「上次有、这次没有」= 删除。
 *
 * `entityKeysKnown = false` 表示这是 L2-2 及以前留下的老基线：这一轮**不做删除检测**
 * （只按空集合处理），等本轮成功同步后写入键集，从下一轮开始才具备删除传播能力。
 * 这条规则很关键：老基线没有键集时如果按「空 = 全都删了」处理，第一次升级就会清库。
 */
data class IncrementalBaseline(
    val manifestEtag: String = "",
    val manifestHash: String = "",
    val files: Map<String, String> = emptyMap(),
    val syncedAt: Long = 0L,
    /** 上次成功同步时的书籍稳定键（[BackupMerger.bookKey]），升序。 */
    val bookKeys: List<String> = emptyList(),
    /** 上次成功同步时的书源键（去空白 url），升序。 */
    val sourceKeys: List<String> = emptyList(),
    /**
     * 基线里是否真的带过键集。
     *
     * 不能用 `bookKeys.isEmpty()` 代替：空书架是合法状态（用户把书全删了），
     * 而老基线是**不知道**。两者必须分开，否则要么升级首轮误删、要么永远检测不到「删空」。
     */
    val entityKeysKnown: Boolean = false,
) {
    /** 从未成功同步过（按 L1-2 布局）。 */
    val isEmpty: Boolean get() = manifestHash.isEmpty() && files.isEmpty()
}

interface IncrementalBaselineStore {
    fun load(): IncrementalBaseline

    fun save(baseline: IncrementalBaseline)
}

/**
 * 基线的纯文本编解码，不引 JSON 库：
 * 引擎要能在纯 JVM 单测里跑完整个流程。
 *
 * 存储格式（UTF-8，`\n` 分隔）：
 * ```
 * v3
 * etag=<base64url>
 * mhash=<hex>
 * syncedAt=<epochMillis>
 * keys=1
 * book=<base64url(bookKey)>
 * src=<base64url(url)>
 * file:data/books/0003.json=<hex>
 * file:data/groups.json=<hex>
 * ```
 * 分片路径是我们自己生成的固定格式（`[a-z0-9/._-]`），不含 `=` / `\n`，可以直接明文，
 * 不必 base64 —— 日志里能直接看懂哪一片变了。
 * 实体键则必须 base64：书键里带 url（可能含 `=`、`&`、`%`），明文会污染行格式。
 *
 * 解码接受 `v2`（L2-2 及以前）和 `v3`；`v2` 读进来 `entityKeysKnown = false`。
 */
object IncrementalBaselineCodec {

    private const val VERSION_PREFIX = "v3"
    private const val VERSION_LEGACY = "v2"
    private const val FILE_PREFIX = "file:"
    private const val BOOK_PREFIX = "book="
    private const val SOURCE_PREFIX = "src="

    fun encode(baseline: IncrementalBaseline): String = buildString {
        append(VERSION_PREFIX).append('\n')
        append("etag=").append(encodeValue(baseline.manifestEtag)).append('\n')
        append("mhash=").append(baseline.manifestHash).append('\n')
        append("syncedAt=").append(baseline.syncedAt).append('\n')
        append("keys=").append(if (baseline.entityKeysKnown) "1" else "0").append('\n')
        for (key in baseline.bookKeys.sorted()) {
            append(BOOK_PREFIX).append(encodeValue(key)).append('\n')
        }
        for (key in baseline.sourceKeys.sorted()) {
            append(SOURCE_PREFIX).append(encodeValue(key)).append('\n')
        }
        for ((path, hash) in baseline.files.entries.sortedBy { it.key }) {
            append(FILE_PREFIX).append(path).append('=').append(hash).append('\n')
        }
    }

    /** 解析失败返回 null（视为首次同步）。基线是缓存，坏了最多多传一轮，不能让同步失败。 */
    fun decode(raw: String?): IncrementalBaseline? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.split('\n')
        val version = lines.firstOrNull()?.trim()
        if (version != VERSION_PREFIX && version != VERSION_LEGACY) return null

        var etag = ""
        var mhash = ""
        var syncedAt = 0L
        var keysKnown = false
        val files = LinkedHashMap<String, String>()
        val bookKeys = ArrayList<String>()
        val sourceKeys = ArrayList<String>()

        for (line in lines.drop(1)) {
            if (line.startsWith(FILE_PREFIX)) {
                val body = line.substring(FILE_PREFIX.length)
                val index = body.lastIndexOf('=')
                if (index <= 0) continue
                files[body.substring(0, index)] = body.substring(index + 1).trim()
                continue
            }
            if (line.startsWith(BOOK_PREFIX)) {
                decodeValue(line.substring(BOOK_PREFIX.length).trim())
                    .takeIf { it.isNotEmpty() }?.let { bookKeys.add(it) }
                continue
            }
            if (line.startsWith(SOURCE_PREFIX)) {
                decodeValue(line.substring(SOURCE_PREFIX.length).trim())
                    .takeIf { it.isNotEmpty() }?.let { sourceKeys.add(it) }
                continue
            }
            val index = line.indexOf('=')
            if (index <= 0) continue
            when (line.substring(0, index).trim()) {
                // v2 的 etag 是明文写的（当时还没引入编码），按 base64 解会得到乱码，
                // 之后拿乱码去发 If-None-Match，条件请求永远对不上。
                "etag" -> etag =
                    if (version == VERSION_LEGACY) line.substring(index + 1).trim()
                    else decodeValue(line.substring(index + 1).trim())
                "mhash" -> mhash = line.substring(index + 1).trim()
                "syncedAt" -> syncedAt = line.substring(index + 1).trim().toLongOrNull() ?: 0L
                "keys" -> keysKnown = line.substring(index + 1).trim() == "1"
            }
        }

        // 清单哈希为空说明上次没成功写进清单，按「未同步」处理，宁可多合并一次
        if (mhash.isEmpty()) return null
        return IncrementalBaseline(
            manifestEtag = etag,
            manifestHash = mhash,
            files = files,
            syncedAt = syncedAt,
            bookKeys = bookKeys.sorted(),
            sourceKeys = sourceKeys.sorted(),
            entityKeysKnown = keysKnown,
        )
    }

    private fun encodeValue(value: String): String =
        if (value.isEmpty()) "" else
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeValue(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching {
            String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)
        }.getOrDefault(value)
    }
}
