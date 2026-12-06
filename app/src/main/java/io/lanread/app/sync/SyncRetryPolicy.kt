package io.lanread.app.sync

/**
 * 后台同步失败后「要不要让 WorkManager 再试一次」的判定。
 *
 * ## 为什么不能一律 retry
 *
 * 改造前的 `SyncWorker` 是 `catch (e: Exception) { Result.retry() }`。它在这里有两个问题：
 *
 * 1. **配置错误重试到天荒地老**：密码填错是 401，重试一万次还是 401，
 *    用户只会看到「每次打开都失败」，却不知道是密码问题；
 * 2. **格式/版本错误重试也没用**：云端是别的应用的文件（[SyncFormatException]）、
 *    或者来自更高版本的澜阅（[UnsupportedSchemaException]），重试不会让文件变得可读。
 *
 * 所以这里的口径是：**只有「过一会儿可能会好」的错误才 retry** ——
 * 网络抖动、超时、5xx、412（别的设备正在写）。其余一律 `Result.success()`，
 * 让这一轮干脆地结束，失败原因已经进了同步历史与通知，用户能看见就够了。
 *
 * 判定只依赖异常类型与消息文本，不碰 Android，纯 JVM 可测。
 */
object SyncRetryPolicy {

    /** 明确的「重试无意义」信号：鉴权失败、地址没填、内容格式不对。 */
    private val PERMANENT_HINTS = listOf("鉴权", "401", "403", "未配置", "无法解析", "不是澜阅", "版本")

    /**
     * @return true 表示值得让 WorkManager 稍后重试。
     */
    fun shouldRetry(e: Throwable): Boolean = when (e) {
        is UnsupportedSchemaException, is SyncFormatException -> false
        is WebDavException -> {
            val text = e.message.orEmpty()
            !PERMANENT_HINTS.any { it in text }
        }
        // 网络层的 IOException（超时、DNS、断流）交给退避策略
        is java.io.IOException -> true
        // 解析、数据库等本地错误重试也不会有新结果
        else -> false
    }
}
