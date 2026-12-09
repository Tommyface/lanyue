package io.lanread.app.sync

/**
 * 按清单把远端分片拼成一份整库。
 *
 * 从 [IncrementalSyncEngine] 原样搬出，只把 `store.read` 与分片大小上限作为依赖注入，
 * 便于单测里直接用内存 fake 覆盖「复用 / 重下 / 清单不一致」三种分支。
 */
internal class RemoteAssembler(
    private val read: (String) -> RemoteFile,
    private val maxFileBytes: Long,
) {

    /**
     * 这里的**复用判据**是「只传差异」的另一半：
     * 若某分片在上次同步后远端没变、且本地这份内容与远端一致，就直接用本地的字节，
     * 不下载。于是「只改了 1 本书」的场景只需要下载 1 片，其余 19 片全部本地复用。
     *
     * @param forceDownloadAll 基线为空（首次见到 v2 布局）时无法判断复用，只能全下。
     */
    fun assemble(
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

            val entry = read(path)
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
}
