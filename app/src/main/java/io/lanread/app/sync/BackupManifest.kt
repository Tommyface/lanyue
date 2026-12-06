package io.lanread.app.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 云端分片清单 `manifest.json`。
 *
 * 它是整个增量同步的**唯一权威**：
 * - 列出云端此刻应该有哪些分片（云端多出来的文件一律没人管，本地从不主动删陌生文件）；
 * - 每个分片记录 sha256 与字节数，用来判断「远端这片变了没」而无需下载内容；
 * - 清单本身的 ETag 是「远端是否被动过」的快判据，两端一致时连分片都不用 GET。
 *
 * 为什么不用「列目录 + 比对 size/mtime」：WebDAV 的 `getlastmodified` 精度只到秒，
 * 且不同网盘对 PUT 后的 mtime 处理不一致；`ETag` 也不保证是内容哈希（坚果云/群晖都不同）。
 * 自己写一份清单，判据就完全在自己手里 —— 这是拾页 `SyncManifest` 的核心经验。
 *
 * 清单缺失（或 404）时进入两条路径：有 `lanread-backup.json` 就走旧版一次性导入，
 * 什么都没有就是首次上传。
 */
@Serializable
data class BackupManifest(
    val app: String = BackupLayout.APP_NAME,
    val format: Int = BackupLayout.FORMAT,
    val schema: Int = BackupMerger.SUPPORTED_SCHEMA,
    /** 书籍总数，只用于展示与熔断判断，同步逻辑不依赖它。 */
    val books: Int = 0,
    val generatedAt: Long = 0L,
    val files: List<BackupManifestFile> = emptyList(),
) {
    /** 路径 → sha256。 */
    fun hashes(): Map<String, String> = files.associate { it.path to it.sha256 }

    fun totalBytes(): Long = files.sumOf { it.size }
}

@Serializable
data class BackupManifestFile(
    val path: String,
    val sha256: String,
    val size: Long,
)

object BackupManifestCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    /** 编码时强制按路径排序，保证同一份内容每次编码结果一致（清单哈希才可比）。 */
    fun encode(manifest: BackupManifest): ByteArray {
        val normalized = manifest.copy(files = manifest.files.sortedBy { it.path })
        return json.encodeToString(BackupManifest.serializer(), normalized).toByteArray(Charsets.UTF_8)
    }

    /**
     * 解码并校验。
     *
     * 这里的每一条校验都对应一个「云端被别人塞了东西」的真实场景：
     * 网盘根目录往往还放着用户自己的文件，一旦 `manifest.json` 是别的东西，
     * 必须立刻停止，绝不能把它当成「空备份」去覆盖本地书架。
     */
    fun decode(bytes: ByteArray): BackupManifest {
        if (bytes.isEmpty()) throw SyncFormatException("云端清单 manifest.json 为空")
        val manifest = try {
            json.decodeFromString(BackupManifest.serializer(), String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SyncFormatException("云端清单 manifest.json 无法解析：${e.message}")
        }

        if (manifest.app != BackupLayout.APP_NAME) {
            throw SyncFormatException("云端清单不是澜阅备份（app=${manifest.app}）")
        }
        if (manifest.format > BackupLayout.FORMAT) {
            // 布局版本超前一律不猜：新版本可能把 refs 拆成别的粒度，
            // 旧客户端按老规则拼出来的库可能是错的。
            throw SyncFormatException(
                "云端备份布局 format=${manifest.format} 高于本机支持的 ${BackupLayout.FORMAT}，请先升级澜阅",
            )
        }
        if (manifest.schema > BackupMerger.SUPPORTED_SCHEMA) {
            throw UnsupportedSchemaException(manifest.schema, BackupMerger.SUPPORTED_SCHEMA)
        }

        val seen = HashSet<String>()
        for (file in manifest.files) {
            if (!BackupLayout.isManaged(file.path)) {
                throw SyncFormatException("云端清单包含未知文件：${file.path}")
            }
            if (!seen.add(file.path)) {
                throw SyncFormatException("云端清单重复列出：${file.path}")
            }
            if (file.size < 0) {
                throw SyncFormatException("云端清单里 ${file.path} 的字节数非法：${file.size}")
            }
            if (file.sha256.isBlank()) {
                throw SyncFormatException("云端清单里 ${file.path} 缺少 sha256")
            }
        }
        return manifest
    }
}
