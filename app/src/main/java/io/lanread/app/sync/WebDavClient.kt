package io.lanread.app.sync

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** WebDAV 侧的不可恢复错误。引擎捕获后终止本次同步，且保证不触碰本地数据库。 */
class WebDavException(message: String) : IOException(message)

/** 远端备份文件的现状。exists=false 表示云端还没有这个文件（首次上传）。 */
data class RemoteFile(
    val exists: Boolean,
    val bytes: ByteArray? = null,
    val etag: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteFile) return false
        return exists == other.exists &&
            etag == other.etag &&
            (bytes?.contentEquals(other.bytes ?: ByteArray(0)) == true)
    }

    override fun hashCode(): Int = 31 * (31 * exists.hashCode() + (etag?.hashCode() ?: 0)) +
        (bytes?.contentHashCode() ?: 0)
}

/** 条件写入的结果。 */
sealed class PutResult {
    data class Ok(val etag: String?) : PutResult()

    /** 412：远端在本次 GET 之后被别人改过，需要重新拉取再合并。 */
    object PreconditionFailed : PutResult()

    data class Failed(val message: String) : PutResult()
}

/**
 * 澜阅专用的极简 WebDAV 客户端。
 *
 * 移植自拾页 `WebDav.kt`，但去掉了 `android.util.Base64`（改为 `java.util.Base64`，
 * minSdk 26 起可用），因此本类 **不依赖 Android SDK**，可直接在纯 JVM 单测中用
 * MockWebServer 验证 ETag / If-Match / 退避策略。
 *
 * 与澜阅原有 `source/WebDav.kt`（L2-9 已随整库链路一起移除）的差异：
 * 1. `fetch()` 返回 ETag，不再只有裸文本 —— 这是并发安全的前提；
 * 2. `upload()` 支持 `If-Match` / `If-None-Match: *` 条件写，避免两台设备静默互相覆盖；
 * 3. 429 按 `Retry-After` 退避、5xx 指数退避，单次请求间 150ms 节流（拾页抗限流做法）；
 * 4. 统一错误语义，401/403 直接抛 [WebDavException]，不再靠返回 null/字符串区分。
 *
 * 沿用 `lanread-backup.json` 作为文件名，L1-2 里它同时充当旧版本客户端的兼容入口。
 */
class WebDavClient(
    private val server: String,
    private val user: String,
    private val pass: String,
    private val fileName: String = FILE_NAME,
    client: OkHttpClient? = null,
    private val throttleMillis: Long = 150L,
    private val maxRetry: Int = 3,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) : RemoteBackup {

    private val http: OkHttpClient = client ?: defaultClient()
    private var lastRequestAt = 0L
    private var dirReady = false

    /** 目录 URL，末尾不带斜杠。 */
    private fun dirUrl(): String = server.trim().trimEnd('/')

    /** 文件 URL。 */
    private fun fileUrl(): String = dirUrl() + "/" + fileName

    /**
     * 探测服务器可用性。成功返回 null，失败返回可直接展示的中文原因。
     * 语义与澜阅原 `source/WebDav.kt` 里的 test() 保持一致（该类已移除），避免设置页行为变化。
     */
    fun test(): String? {
        val request = baseRequest(fileUrl()).get().build()
        return try {
            execute(request).use { response ->
                when {
                    response.isSuccessful -> null
                    response.code == 404 -> null // 目录可访问但文件还不存在，视为连通
                    response.code == 401 || response.code == 403 -> "鉴权失败，请检查用户名和密码"
                    else -> "服务器返回 HTTP ${response.code}"
                }
            }
        } catch (e: IOException) {
            "网络错误：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 拉取远端备份。
     *
     * @throws WebDavException 鉴权失败、网络失败、或远端响应异常时抛出。
     *   引擎据此判定「远端不可信」，直接中止同步，本地一个字节都不动
     *   —— 对应拾页 `SyncEngine` 里「首次 listAll() 失败即整体取消」的保护。
     */
    override fun fetch(): RemoteFile {
        val request = baseRequest(fileUrl()).get().build()
        try {
            execute(request).use { response ->
                if (response.code == 404) {
                    return RemoteFile(exists = false)
                }
                if (response.code == 401 || response.code == 403) {
                    throw WebDavException("鉴权失败，请检查 WebDAV 用户名和密码")
                }
                if (!response.isSuccessful) {
                    throw WebDavException("下载备份失败：HTTP ${response.code}")
                }
                val body = response.body?.bytes() ?: ByteArray(0)
                if (body.isEmpty()) {
                    throw WebDavException("远端备份文件为空，已中止同步以保护本地数据")
                }
                return RemoteFile(
                    exists = true,
                    bytes = body,
                    etag = normalizeEtag(response.header("ETag")),
                )
            }
        } catch (e: WebDavException) {
            throw e
        } catch (e: IOException) {
            throw WebDavException("网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 条件写入远端备份。
     *
     * @param ifMatch 上一次 `fetch()` 拿到的 ETag；非空时发送 `If-Match`，
     *   远端若已被别的设备改动会返回 412（[PutResult.PreconditionFailed]）。
     * @param createOnly true 时发送 `If-None-Match: *`，用于首次上传，
     *   防止两台设备同时首传时后者覆盖前者。
     */
    override fun upload(bytes: ByteArray, ifMatch: String?, createOnly: Boolean): PutResult {
        ensureDir()
        val builder = baseRequest(fileUrl())
            .put(bytes.toRequestBody(JSON_MEDIA))
        if (!ifMatch.isNullOrEmpty()) builder.header("If-Match", ifMatch)
        if (createOnly) builder.header("If-None-Match", "*")

        return try {
            execute(builder.build()).use { response ->
                when {
                    response.code == 412 -> PutResult.PreconditionFailed
                    response.isSuccessful -> PutResult.Ok(normalizeEtag(response.header("ETag")))
                    response.code == 401 || response.code == 403 ->
                        PutResult.Failed("鉴权失败，请检查 WebDAV 用户名和密码")
                    response.code == 507 -> PutResult.Failed("网盘空间不足，无法上传备份")
                    else -> PutResult.Failed("上传备份失败：HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            PutResult.Failed("网络错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 首次上传前补建目录，失败不致命（部分网盘根目录不允许 MKCOL）。 */
    private fun ensureDir() {
        if (dirReady) return
        val request = baseRequest(dirUrl()).method("MKCOL", null).build()
        runCatching { execute(request).close() }
        dirReady = true
    }

    private fun baseRequest(url: String): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", Credentials.basic(user, pass))

    /**
     * 带节流与退避的执行器。
     * 429 优先读 `Retry-After`；5xx 走指数退避。重试耗尽后把最后一个响应交回调用方，
     * 由调用方按状态码给出具体错误，避免错误信息丢失。
     */
    private fun execute(request: Request): Response {
        var attempt = 0
        while (true) {
            throttle()
            val response = http.newCall(request).execute()
            val code = response.code
            val retryable = code == 429 || code in 500..599
            if (!retryable || attempt >= maxRetry) return response
            val wait = if (code == 429) retryAfterMillis(response) ?: backoff(attempt)
            else backoff(attempt)
            response.close()
            attempt++
            sleeper(wait)
        }
    }

    private fun throttle() {
        val now = clock()
        if (lastRequestAt > 0) {
            val gap = now - lastRequestAt
            if (gap < throttleMillis) sleeper(throttleMillis - gap)
        }
        lastRequestAt = clock()
    }

    private fun retryAfterMillis(response: Response): Long? {
        val raw = response.header("Retry-After") ?: return null
        val seconds = raw.trim().toLongOrNull() ?: return null
        return (seconds * 1000L).coerceIn(0L, MAX_WAIT_MILLIS)
    }

    private fun backoff(attempt: Int): Long =
        (500L shl attempt).coerceAtMost(MAX_WAIT_MILLIS)

    /** 去掉 ETag 的 W/ 弱校验前缀和引号，便于作为 If-Match 原样回传。 */
    private fun normalizeEtag(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.removePrefix("W/").trim().trim('"')
    }

    companion object {
        const val FILE_NAME = "lanread-backup.json"

        private const val MAX_WAIT_MILLIS = 8_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
