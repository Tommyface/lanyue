package io.lanread.app.source

/** v0.4.65：镜像重试预算——最多 3 台候选，单台 4s，整体不超过 8s */
internal const val MIRROR_MAX_CANDIDATES = 3
internal const val MIRROR_SINGLE_TIMEOUT_MS = 4_000L
internal const val MIRROR_TOTAL_BUDGET_MS = 8_000L

/**
 * v0.4.65：镜像候选白名单——只接受 jsLib 里出现的常规公网域名。
 * 旧实现从 jsLib 任意抓 `https?://xxx` 就当镜像，`http://127.0.0.1:8080`、
 * `http://10.x`、`https://192.168.x` 之类也会被请求，等于让源文件驱动内网探测。
 */
internal fun isPlausibleMirrorHost(host: String?, sourceHost: String): Boolean {
    val h = host?.trim()?.lowercase() ?: return false
    if (h.isBlank() || h == sourceHost) return false
    if (h == "localhost" || h.endsWith(".local")) return false
    if (h.none { it == '.' }) return false
    // 纯 IPv4 / IPv6 字面量直接拒绝
    if (h.all { it.isDigit() || it == '.' }) return false
    if (h.contains(':') || h.startsWith("[") || h.endsWith("]")) return false
    // 常规域名：字母数字 + 连字符 + 点，且每段非空
    val segs = h.split('.')
    if (segs.any { it.isEmpty() || it.startsWith("-") || it.endsWith("-") }) return false
    if (!segs.all { seg -> seg.all { it.isLetterOrDigit() || it == '-' } }) return false
    // 内网/环回网段
    if (Regex("^(10|127)\\.\\d+\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^192\\.168\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+$").matches(h)) return false
    if (Regex("^169\\.254\\.\\d+\\.\\d+$").matches(h)) return false
    return true
}
