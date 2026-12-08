package io.lanread.app.sync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 远端**多文件**存储的最小接口。
 *
 * 与 L1-1 的 [RemoteBackup]（单文件 `fetch`/`upload`）并列存在，不替换它：
 * `WebDavClient` 仍服务于「只认 `lanread-backup.json` 的老路径」，
 * L1-2 的增量引擎只依赖本接口，因此所有分支都能用内存 fake 在纯 JVM 单测里跑完。
 */
interface RemoteStore {

    /** 读一个分片。路径不存在返回 [RemoteFile.exists] = false，其余错误一律抛出。 */
    fun read(path: String): RemoteFile

    /**
     * 写一个分片。
     *
     * @param ifMatch 非空时发送 `If-Match`，远端已变则返回 [PutResult.PreconditionFailed]。
     * @param createOnly true 时发送 `If-None-Match: *`，用于首次上传清单。
     */
    fun write(
        path: String,
        bytes: ByteArray,
        ifMatch: String? = null,
        createOnly: Boolean = false,
    ): PutResult

    /** 删除一个分片。文件本就不存在视为成功。 */
    fun delete(path: String): Boolean
}

/**
 * [RemoteStore] 的 WebDAV 实现。
 *
 * 状态码语义集中在这里，且与 [WebDavClient] 保持同一套口径：
 * 401/403 → [WebDavException]（鉴权问题，用户要改设置，重试没意义）；
 * 412 → [PutResult.PreconditionFailed]（并发写，引擎重来一轮）；
 * 507 → 空间不足；其余非 2xx → [PutResult.Failed]。
 */
class WebDavStore(
    private val transport: WebDavTransport,
) : RemoteStore {

    override fun read(path: String): RemoteFile {
        val request = transport.newRequest(path).get().build()
        transport.execute(request).use { response ->
            when {
                response.code == 404 -> return RemoteFile(exists = false)
                response.code == 401 || response.code == 403 ->
                    throw WebDavException("鉴权失败，请检查 WebDAV 用户名和密码")
                !response.isSuccessful ->
                    throw WebDavException("下载 $path 失败：HTTP ${response.code}")
            }
            // v0.4.65：先看 Content-Length 再决定是否下body——旧版无脑 bytes()，
            // 云端被换成超大文件（或恶意 WebDAV）会直接把进程 OOM 掉。
            val declared = response.header("Content-Length")?.toLongOrNull() ?: -1L
            if (declared > MAX_DOWNLOAD_BYTES) {
                throw SyncFormatException(
                    "云端文件 $path 过大（${declared / 1024 / 1024} MB，上限 ${MAX_DOWNLOAD_BYTES / 1024 / 1024} MB）"
                )
            }
            val body = response.body?.let { rb ->
                val src = rb.byteStream()
                val out = java.io.ByteArrayOutputStream(
                    if (declared > 0L) declared.toInt().coerceAtMost(1 shl 20) else 8192
                )
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw SyncFormatException("云端文件 $path 超过大小上限")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: ByteArray(0)
            if (body.isEmpty()) {
                throw SyncFormatException("云端文件 $path 为空")
            }
            return RemoteFile(
                exists = true,
                bytes = body,
                etag = Etag.normalize(response.header("ETag")),
            )
        }
    }

    override fun write(path: String, bytes: ByteArray, ifMatch: String?, createOnly: Boolean): PutResult {
        transport.ensureCollection(transport.parentOf(path))

        val builder = transport.newRequest(path).put(bytes.toRequestBody(JSON_MEDIA))
        if (!ifMatch.isNullOrEmpty()) builder.header("If-Match", ifMatch)
        if (createOnly) builder.header("If-None-Match", "*")

        return transport.execute(builder.build()).use { response ->
            when {
                response.code == 412 -> PutResult.PreconditionFailed
                response.isSuccessful -> PutResult.Ok(Etag.normalize(response.header("ETag")))
                response.code == 401 || response.code == 403 ->
                    PutResult.Failed("鉴权失败，请检查 WebDAV 用户名和密码")
                response.code == 507 -> PutResult.Failed("网盘空间不足，无法上传 $path")
                else -> PutResult.Failed("上传 $path 失败：HTTP ${response.code}")
            }
        }
    }

    override fun delete(path: String): Boolean {
        val request = transport.newRequest(path).delete().build()
        transport.execute(request).use { response ->
            if (response.isSuccessful || response.code == 404) return true
            if (response.code == 401 || response.code == 403) {
                throw WebDavException("鉴权失败，请检查 WebDAV 用户名和密码")
            }
            throw WebDavException("删除 $path 失败：HTTP ${response.code}")
        }
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/** v0.4.65：单个云端文件下载上限（清单/分片都可能被外部替换） */
private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
