package io.lanread.app.source

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.Option
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Legado 规则求值引擎（兼容子集）—— 书源 + 订阅源 + 漫画源共用。
 *
 * 支持：
 *  - @css: 前缀 CSS 选择器（含 @attr 后缀）
 *  - $. / @json: / [ 开头的 JSONPath；JSON 对象上下文的无前缀字段名取值
 *  - @js: 与 {{...}} 模板（内容自动分流：规则表达式 / JS 脚本）
 *  - <js>...</js> 两段式规则：先执行 JS，返回值（JSON 字符串）作为新上下文，
 *    再求值剩余部分（如 "$.list"）
 *  - class.xxx / tag.xxx / id.xxx + 数字索引（含负索引 span.-1）+ @attr
 *  - 无前缀 token 的标签名识别（a/p/span/h2 直接按标签）
 *  - 规则末尾 ##regex[##replace] 净化；&& 并列 / || 兜底
 *  - jsLib 全局库注入 + java/cache/source 绑定（toast/put/get 变量存储）
 *  - baseUrl 变量注入（init/content 等规则的 JS 可读取当前页 URL）
 *  - ClassShutter 沙箱（jsoup / java 基础类 / crypto / net / io）
 * 暂不支持：XPath（// 开头）、对象型复合规则、POST 搜索
 */

/** jsLib 里的 java.* 扩展（Legado JsExtensions 兼容子集，v0.4.22 大幅补齐） */
class JsExt(
    private val store: MutableMap<String, String?> = ConcurrentHashMap(),
    private val toastFn: (String) -> Unit = {}
) {
    fun toast(s: String?) {
        if (s != null) toastFn(s)
    }

    fun longToast(s: String?) {
        if (s != null) toastFn(s)
    }

    fun log(s: String?) {
        if (s != null) println("[js] $s")
    }

    fun put(k: String?, v: String?) {
        if (k != null) store[k] = v
    }

    fun get(k: String?): String? = k?.let { store[it] }

    /** 源变量编辑 UI 用：全部变量快照 */
    fun all(): Map<String, String?> = store.toMap()

    fun remove(k: String?) {
        if (k != null) store.remove(k)
    }

    /** WebView 的 UA（源按浏览器口径拼请求时用） */
    fun getWebViewUA(): String = Http.UA

    /**
     * Legado java.ajax：url 支持 `URL,{options}`（POST/body/headers/charset——Http 层解析）。
     * 燃文（取首页令牌再 POST）/ 群小说（_token）/ 茂林 / 书山聚合等源的 searchUrl 全靠它。
     * 失败返回 null（调用方脚本自行兜底）。
     */
    fun ajax(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            Http.get(url, null, null)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * java.post(url, body, headers)：OmoFun OM_pass 种 cookie、燃文 API POST 等用。
     * headers 参数接受 JS 对象（Rhino NativeJavaObject 映射）或 JSON 字符串。
     * 返回响应体（失败 null）。
     */
    fun post(url: String?, body: String?, headers: Any?): String? {
        if (url.isNullOrBlank()) return null
        val hs = headersToMap(headers)
        val opts = Http.ReqOpts(method = "POST", body = body ?: "", headers = hs)
        return try {
            Http.get(url, null, null, opts)
        } catch (e: Exception) {
            null
        }
    }

    /** java.connect(urlStr)：Legado 简化连接（GET），返回可 body() 的对象；这里直接返回体字符串包装 */
    fun connect(url: String?): ResponseWrap? {
        if (url.isNullOrBlank()) return null
        return try {
            ResponseWrap(Http.get(url, null, null))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * v0.4.24：java.get(urlStr, options)——无忧书城族写法 `java.get(su,{}).headers('Location')`：
     * 返回 Response 包装（headers(name)/body()）。options 兼容 JS 对象/JSON 字符串/空。
     * 与存量 get(k)（变量存取）同名重载：Rhino 按参数个数分发，单参为存取、双参为 HTTP。
     */
    fun get(url: String?, options: Any?): ResponseWrap? {
        if (url.isNullOrBlank()) return null
        val hs = headersToMap(options)
        val opts = Http.ReqOpts(method = "GET", headers = hs)
        return try {
            ResponseWrap(Http.get(url, null, null, opts))
        } catch (e: Exception) {
            null
        }
    }

    /** OmoFun 的 r.body() 调用形态（connect/get 返回值链式取体）；headers(name) 供重定向读取 */
    class ResponseWrap(private val bodyStr: String) {
        fun body(): String = bodyStr
        fun headers(name: String?): String? {
            if (name == null) return null
            // v0.4.65：按调用线程取本次响应头，避免并发多源互相串头
            val h = Http.headers()
            return (h[name] ?: h[name.lowercase()])?.firstOrNull()
        }
        override fun toString(): String = bodyStr
    }

    /** 设备标识（1336 合集里源拼签名用）——固定值，不暴露真机信息 */
    fun androidId(): String = "lanread0000device"
    fun deviceID(imei: String?): String = "86${(imei ?: "").hashCode().toLong().let { if (it < 0) -it else it }}"

    /** v0.4.25：java.webView(html, url, script)——WebView 同步执行桥（8140 爱看吧型源：
     * 在 WebView 里跑同步 XHR 取正文，script 完成值即结果）。Legado 同名 API 的等价实现。 */
    fun webView(html: String?, url: String?, script: String?): String? {
        if (html.isNullOrBlank() || script.isNullOrBlank()) return null
        return WebViewBridge.run(html, url, script)
    }

    /** v0.4.30：java.openUrl(url)——书山聚合等源搜索时后台弹窗加载页面取结果：
     * Legado 同名 API（打开 URL 返回页面 HTML）。与 ajax 区别：openUrl 语义为"打开页面"，
     * 书源脚本据此判断页面内容再提取搜索结果。 */
    fun openUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            Http.get(url, null, null)
        } catch (e: Exception) {
            null
        }
    }

    /** v0.4.24：DESede（3DES）加密——245 集综合源的 token 签名 */
    fun tripleDESEncodeBase64(data: String?, key: String?): String? {
        if (data == null || key == null) return null
        return runCatching {
            val des = javax.crypto.spec.DESedeKeySpec(key.toByteArray(Charsets.UTF_8))
            val factory = javax.crypto.SecretKeyFactory.getInstance("DESede")
            val cipher = javax.crypto.Cipher.getInstance("DESede/ECB/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, factory.generateSecret(des))
            android.util.Base64.encodeToString(cipher.doFinal(data.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
        }.getOrNull()
    }

    /** JS 传入的 headers（NativeJavaObject/Map/JSON 字符串）→ Map */
    private fun headersToMap(headers: Any?): Map<String, String> {
        return when (headers) {
            null -> emptyMap()
            is Map<*, *> -> headers.entries.associate { it.key.toString() to (it.value?.toString() ?: "") }
            else -> {
                // JS 对象：通过 Rhino Scriptable 取键（Json 序列化最稳）
                val s = headers.toString()
                if (s.trimStart().startsWith("{")) {
                    Http.parseHeaders(s) ?: emptyMap()
                } else emptyMap()
            }
        }
    }

    /** 批量 ajax（部分源聚合线路探测用）；输入 JS 数组（Rhino NativeArray 即 List） */
    fun ajaxAll(urls: Any?): Any? {
        val list = urls as? List<*> ?: return null
        val out = ArrayList<String?>(list.size)
        for (u in list) out.add(ajax(u?.toString()))
        return out
    }

    /**
     * java.getString(rule)：对当前规则上下文求值（933 订阅源 ruleContent 第一句
     * `java.getString('h1@text')`）。上下文由 evalJsRaw 在执行前写入 ThreadLocal。
     * String 上下文（原网页 HTML）先 Jsoup 解析再选——getString 的 css 分支只认 Element。
     */
    fun getString(rule: String?): String? {
        val rc = currentRuleEval.get() ?: return null
        if (rule.isNullOrBlank()) return null
        return Analyzer.getString(rule, htmlCtx(rc.ctx), rc.vars, rc.jsLib, rc.bindings)
    }

    /** java.getElements(rule)：按列表选择器取元素集合（返回 jsoup Elements，List 兼容） */
    fun getElements(rule: String?): Any? {
        val rc = currentRuleEval.get() ?: return null
        if (rule.isNullOrBlank()) return null
        val root = htmlCtx(rc.ctx).asElement() ?: return null
        val (css, _) = splitSelector(rule.trim().removePrefix("@css:"))
        return root.select(css)
    }

    private fun htmlCtx(ctx: Ctx): Ctx = when (val v = ctx.value) {
        is Element, is Document -> ctx
        is String -> runCatching { Ctx(Jsoup.parse(v, "")) }.getOrDefault(ctx)
        else -> ctx
    }

    // ---------------- 编码 / 哈希 ----------------

    fun base64Encode(s: String?): String? =
        s?.let { android.util.Base64.encodeToString(it.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) }

    fun base64Decode(s: String?): String? =
        s?.let { String(base64DecodeToByteArray(it) ?: return null, Charsets.UTF_8) }

    fun base64DecodeToByteArray(s: String?): ByteArray? =
        s?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }.getOrNull() }

    fun base64EncodeToByteArray(b: ByteArray?): String? =
        b?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }

    fun strToBytes(s: String?): ByteArray? = s?.toByteArray(Charsets.UTF_8)

    fun hexDecodeToByteArray(hex: String?): ByteArray? {
        if (hex == null) return null
        val h = hex.trim()
        if (h.length % 2 != 0) return null
        return runCatching {
            val out = ByteArray(h.length / 2)
            for (i in out.indices) out[i] = h.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            out
        }.getOrNull()
    }

    fun hexDecodeToString(hex: String?): String? =
        hexDecodeToByteArray(hex)?.toString(Charsets.UTF_8)

    fun md5Encode(s: String?): String? {
        if (s == null) return null
        return runCatching {
            val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            d.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.getOrNull()
    }

    // ---------------- URI 编码（OmoFun 等源拼搜索路径用） ----------------

    /** JS encodeURI 语义：保留 /?&=@+$#等 URI 保留字符 */
    fun encodeURI(s: String?): String? = encodeWith(s, KEEP_URI)

    /** JS encodeURIComponent 语义 */
    fun encodeURIComponent(s: String?): String? = encodeWith(s, KEEP_NONE)

    fun decodeURI(s: String?): String? = decodeWith(s)

    fun decodeURIComponent(s: String?): String? = decodeWith(s)

    private val KEEP_URI = setOf(';', '/', '?', ':', '@', '&', '=', '+', '$', ',', '#', '-', '_', '.', '!', '~', '*', '\'', '(', ')')
    private val KEEP_NONE = setOf('-', '_', '.', '!', '~', '*', '\'', '(', ')')

    private fun encodeWith(s: String?, keep: Set<Char>): String? {
        if (s == null) return null
        val enc = java.net.URLEncoder.encode(s, "UTF-8")
        val sb = StringBuilder(enc.length)
        for (c in enc) {
            when {
                c == '+' -> sb.append("%20")
                c == '%' -> sb.append(c)
                keep.contains(c) -> sb.append(c)
                else -> sb.append(c)
            }
        }
        // URLEncoder 会转义的保留字符还原回 keep 集合成员
        var out = sb.toString()
        for (k in keep) {
            val hex = "%" + "%02X".format(k.code)
            out = out.replace(hex, k.toString())
        }
        return out
    }

    private fun decodeWith(s: String?): String? {
        if (s == null) return null
        return runCatching { java.net.URLDecoder.decode(s.replace("+", "%20"), "UTF-8") }.getOrNull()
    }

    /**
     * Legado 同名 API（v0.4.19 起，v0.4.22 扩参数）：key/iv 可为 String（UTF-8 字节）
     * 或 byte[]（OmoFun 先 java.strToBytes/java.hexDecodeToByteArray 再传入）。
     */
    fun createSymmetricCrypto(transformation: String?, key: Any?, iv: Any?): SymmetricCrypto? {
        if (transformation.isNullOrBlank() || key == null) return null
        val keyBytes = bytesOf(key) ?: return null
        val ivBytes = iv?.let { bytesOf(it) } ?: keyBytes
        return try {
            SymmetricCrypto(transformation.lowercase(), keyBytes, ivBytes)
        } catch (e: Exception) {
            null
        }
    }

    private fun bytesOf(v: Any?): ByteArray? = when (v) {
        is String -> v.toByteArray(Charsets.UTF_8)
        is ByteArray -> v
        else -> null
    }

    class SymmetricCrypto(
        private val transformation: String,
        private val key: ByteArray,
        private val iv: ByteArray
    ) {
        /** 解密（图片字节等）：fail 返回 null（调用方 fallback 原始数据） */
        fun decrypt(data: Any?): ByteArray? = decryptBytes(
            when (data) {
                null -> null
                is ByteArray -> data
                else -> runCatching { android.util.Base64.decode(data.toString(), android.util.Base64.DEFAULT) }
                    .getOrElse { data.toString().toByteArray(Charsets.UTF_8) }
            }
        )

        /** 解密为字符串（OmoFun 视频播放地址：c.decryptStr(cipher)） */
        fun decryptStr(data: Any?): String? = decrypt(data)?.toString(Charsets.UTF_8)

        /** v0.4.24：加密（点众阅读族 c.encrypt(JSON.stringify(data)) → 返回 ByteArray） */
        fun encrypt(data: Any?): ByteArray? = encryptBytes(
            when (data) {
                null -> null
                is ByteArray -> data
                else -> data.toString().toByteArray(Charsets.UTF_8)
            }
        )

        fun encryptBytes(data: ByteArray?): ByteArray? {
            if (data == null || data.isEmpty()) return null
            return try {
                val t = transformation.replace("pkcs7padding", "pkcs5padding")
                val cipher = javax.crypto.Cipher.getInstance(t)
                val sks = javax.crypto.spec.SecretKeySpec(key, t.substringBefore('/').uppercase())
                when (t.substringAfter('/').substringBefore('/')) {
                    "cbc", "cfb", "ofb", "ctr" -> {
                        val ivx = ByteArray(16) { if (it < iv.size && it < 16) iv[it] else 0 }
                        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, sks, javax.crypto.spec.IvParameterSpec(ivx))
                    }
                    else -> cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, sks)
                }
                val out = cipher.doFinal(data)
                if (out != null && out.isNotEmpty()) out else null
            } catch (e: Exception) {
                null
            }
        }

        fun decryptBytes(data: ByteArray?): ByteArray? {
            if (data == null || data.isEmpty()) return null
            return try {
                // javax.crypto 不认 pkcs7padding 名称（AES 下与 PKCS5 等价）；Android 亦兼容
                val t = transformation.replace("pkcs7padding", "pkcs5padding")
                val cipher = javax.crypto.Cipher.getInstance(t)
                val sks = javax.crypto.spec.SecretKeySpec(key, t.substringBefore('/').uppercase())
                when (t.substringAfter('/').substringBefore('/')) {
                    "cbc", "cfb", "ofb", "ctr" -> {
                        // IV 必须与块长一致（AES=16）：密钥短时补零，长时截断
                        val ivx = ByteArray(16) { if (it < iv.size && it < 16) iv[it] else 0 }
                        cipher.init(
                            javax.crypto.Cipher.DECRYPT_MODE, sks,
                            javax.crypto.spec.IvParameterSpec(ivx)
                        )
                    }
                    else -> cipher.init(javax.crypto.Cipher.DECRYPT_MODE, sks)
                }
                val out = cipher.doFinal(data)
                // PKCS5 去填充（块对齐失败时返回 null 走 fallback）
                if (out != null && out.isNotEmpty()) out else null
            } catch (e: Exception) {
                null
            }
        }
    }
}

