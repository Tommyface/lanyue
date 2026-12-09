package io.lanread.app.source

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray

/**
 * Legado 订阅源（RssSource）模型 —— 兼容子集。
 * 只声明本应用消费的字段，其余由 ignoreUnknownKeys 忽略。
 */
@Serializable
data class RssSource(
    val sourceName: String = "",
    val sourceUrl: String = "",
    val sourceGroup: String? = null,
    val sourceIcon: String? = null,
    val header: String? = null,        // 源自定义请求头（JSON 字符串）
    val sortUrl: String? = null,          // 分组入口：每行 "名称::URL"
    val articleStyle: Int? = null,        // 0=纯文本 1=自定义HTML
    val enableJs: Boolean? = null,
    val jsLib: String? = null,            // 全局 JS 库（函数定义）
    val style: String? = null,            // 正文页 CSS
    val ruleArticles: String? = null,     // 文章列表规则
    val ruleTitle: String? = null,
    val ruleLink: String? = null,
    val rulePubDate: String? = null,
    val ruleDescription: String? = null, // 正文模板（可含 {{规则}}/{{JS}}）
    val ruleContent: String? = null,     // v0.4.20：详情页内容规则（视频源自绘播放器 HTML）
    val ruleImage: String? = null,        // v0.4.20：列表封面规则
    val searchUrl: String? = null,        // v0.4.20：搜索 URL（视频订阅源搜索）
    val ruleNextPage: String? = null,
    val enabled: Boolean? = null,
    val singleUrl: Boolean? = null,
    val loadWithBaseUrl: Boolean? = null,
    val enabledCookieJar: Boolean? = null,
    val cacheFirst: Boolean? = null,
    val showWebLog: Boolean? = null,
    val preload: Boolean? = null,
    val customOrder: Int? = null,
    val lastUpdateTime: Long? = null,
    val type: Int? = null
) {
    /** 解析 sortUrl 为分组列表（丢弃无 :: 的行）；无 sortUrl 时兜底单分组=源首页（singleUrl 类） */
    fun groups(): List<RssGroup> {
        val raw = sortUrl
        if (raw.isNullOrBlank()) return listOf(RssGroup("首页", sourceUrl))
        val parsed = raw.split('\n')
            .mapNotNull { line ->
                val i = line.indexOf("::")
                if (i <= 0) return@mapNotNull null
                val title = line.substring(0, i).trim()
                val url = line.substring(i + 2).trim()
                if (title.isEmpty() || url.isEmpty()) return@mapNotNull null
                RssGroup(title, url)
            }
        // v0.4.65：SortUrl 写了但一行都没解析出（缺 :: / 格式错）时不再返回空列表——
        // 旧行为让 UI 直接提示"分组索引越界"，整源不可用；这里兜底成单分组=源首页。
        return parsed.ifEmpty { listOf(RssGroup("首页", sourceUrl)) }
    }

    /**
     * v0.4.66（T-26）：源里声明了、但本版本尚未实现（或仅部分实现）的能力。
     * 用于在「源变量」弹窗里如实告知用户，避免字段"只声明不生效"被误认为可用。
     */
    fun unsupportedCapabilities(): List<String> {
        val out = ArrayList<String>(2)
        if (cacheFirst == true) {
            out.add("cacheFirst：本版本暂未启用本地快照缓存，仍按实时拉取")
        }
        if (enabledCookieJar == true) {
            out.add("enabledCookieJar：本版本未按源隔离 Cookie，使用应用内共享 Cookie")
        }
        return out
    }
}

data class RssGroup(val title: String, val urlTemplate: String)

object RssSourceParser {

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseText(text: String): List<RssSource> {
        // v0.4.22：剥离 UTF-8 BOM（Windows 下载的源 JSON 常带）
        val trimmed = text.trim().removePrefix("﻿")
        if (trimmed.isEmpty()) return emptyList()
        return try {
            if (trimmed.startsWith("[")) {
                val arr: JsonArray = json.parseToJsonElement(trimmed).jsonArray
                arr.mapNotNull { el ->
                    runCatching { json.decodeFromJsonElement(RssSource.serializer(), el) }.getOrNull()
                }
            } else {
                listOf(json.decodeFromString(RssSource.serializer(), trimmed))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun parseSingle(storedJson: String): RssSource? = try {
        json.decodeFromString(RssSource.serializer(), storedJson)
    } catch (e: Exception) {
        null
    }

    /** 判断文本是不是订阅源（区分于书源）：有 sourceName+sourceUrl 且带订阅源特征字段 */
    fun looksLikeRss(text: String): Boolean {
        val list = parseText(text)
        if (list.isEmpty()) return false
        return list.any {
            it.sourceName.isNotBlank() && it.sourceUrl.isNotBlank() &&
                (it.ruleArticles != null || it.sortUrl != null)
        }
    }
}
