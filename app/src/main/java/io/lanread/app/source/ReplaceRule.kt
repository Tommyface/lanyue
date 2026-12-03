package io.lanread.app.source

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray

/**
 * Legado replace-rule compatible model (JSON field subset actually consumed).
 * Import tolerates both "isRegex" and legacy "regex" flags; unknown fields ignored.
 */
@Serializable
data class LegadoReplaceRule(
    val name: String = "",
    val group: String? = null,
    val pattern: String = "",
    val replacement: String = "",
    val scope: String? = null,
    val isRegex: Boolean? = null,
    val regex: Boolean? = null,       // legacy field name used by some exports
    val enabled: Boolean? = null,
    val sortNumber: Int? = null
) {
    val effectiveIsRegex: Boolean get() = isRegex ?: regex ?: false
}

/** Shared in-memory rule shape used by the engine (decoupled from Room entity). */
data class ActiveReplaceRule(
    val pattern: String,
    val replacement: String,
    val scope: String,
    val isRegex: Boolean
)

object ReplaceRuleParser {

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /** Parse a legado-format JSON array (or single object) of replace rules. */
    fun parseText(text: String): List<LegadoReplaceRule> {
        val trimmed = text.trim().removePrefix("﻿")
        if (trimmed.isEmpty()) return emptyList()
        return try {
            if (trimmed.startsWith("[")) {
                val arr: JsonArray = json.parseToJsonElement(trimmed).jsonArray
                arr.mapNotNull { el ->
                    runCatching { json.decodeFromJsonElement(LegadoReplaceRule.serializer(), el) }.getOrNull()
                }
            } else {
                val el = json.parseToJsonElement(trimmed)
                listOf(json.decodeFromJsonElement(LegadoReplaceRule.serializer(), el))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Export rules back to legado-format JSON array (round-trip compatible). */
    fun export(rules: List<LegadoReplaceRule>): String {
        val arr = JsonArray(rules.map { r ->
            val obj = runCatching {
                json.encodeToJsonElement(LegadoReplaceRule.serializer(), r) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            JsonObject(obj.toMutableMap().apply {
                // normalize: always emit the modern flag, drop legacy alias on export
                put("isRegex", JsonPrimitive(r.effectiveIsRegex))
                remove("regex")
            })
        })
        return arr.toString()
    }
}

/**
 * Chained content sanitizing: applies enabled rules in order to chapter content.
 * Runs before markdown strip / sanitizeHtml in the reader pipeline.
 */
object ReplaceEngine {

    /** Resolve whether a rule applies to the given source (scope filter). */
    fun ruleApplies(scope: String, sourceUrl: String, sourceName: String): Boolean {
        val s = scope.trim()
        if (s.isEmpty()) return true
        // legado scope: segments separated by || ; prefix ! excludes
        val segments = s.split("||")
        var included = false
        var hasInclude = false
        for (raw in segments) {
            val seg = raw.trim()
            if (seg.isEmpty()) continue
            if (seg.startsWith("!")) {
                val neg = seg.removePrefix("!").trim()
                if (matchTarget(neg, sourceUrl, sourceName)) return false
            } else {
                hasInclude = true
                if (matchTarget(seg, sourceUrl, sourceName)) included = true
            }
        }
        return if (hasInclude) included else true
    }

    private fun matchTarget(target: String, sourceUrl: String, sourceName: String): Boolean =
        sourceName.contains(target) || sourceUrl.contains(target)

    /** Apply one rule; invalid regex patterns are skipped silently. */
    fun applyOne(content: String, rule: ActiveReplaceRule): String {
        if (rule.pattern.isEmpty()) return content
        return if (rule.isRegex) {
            val regex = runCatching { Regex(rule.pattern) }.getOrNull() ?: return content
            regex.replace(content, rule.replacement)
        } else {
            content.replace(rule.pattern, rule.replacement)
        }
    }

    /** Apply the full chain (only rules whose scope matches the source). */
    fun apply(
        content: String,
        rules: List<ActiveReplaceRule>,
        sourceUrl: String,
        sourceName: String
    ): String {
        var out = content
        for (r in rules) {
            if (!ruleApplies(r.scope, sourceUrl, sourceName)) continue
            out = applyOne(out, r)
        }
        return out
    }
}
