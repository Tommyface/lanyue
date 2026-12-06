package io.lanread.app.sync

import kotlinx.serialization.json.Json

/**
 * 预检结论。分级的原则是：**能明确判断会伤到别人数据的，必须阻断；判断不了的，只提示**。
 */
enum class PreflightLevel {
    /** 目录是空的，直接可以用。 */
    EMPTY,

    /** 目录里已经是澜阅的备份（manifest 或 legacy），可以直接同步。 */
    READY,

    /** 目录里有其它文件，但没占用澜阅的文件名。能同步，但会把书库塞进别人的目录。 */
    FOREIGN_FILES,

    /** 目录里的 `manifest.json` 属于别的应用。**必须阻断**，否则会覆盖对方的分片。 */
    FOREIGN_LAYOUT,

    /** 服务端不支持列目录，也没探测到澜阅备份 —— 既不能说安全，也不能说危险。 */
    UNKNOWN,
}

/**
 * 预检结果。
 *
 * @param entries 与澜阅无关的条目（已去掉 `manifest.json` / `lanread-backup.json` / `data/`）。
 * @param suggestedUrl 建议改用的专用子目录，一律由当前地址派生，不需要用户重新拼。
 * @param rootSuspected 当前地址的 path 为空，基本可以确定是网盘根目录。
 */
data class PreflightReport(
    val level: PreflightLevel,
    val entries: List<String> = emptyList(),
    val suggestedUrl: String,
    val rootSuspected: Boolean = false,
    val message: String = "",
) {
    /** 阻断同步。只有「别人的 manifest」够格，其它情况都交给用户决定。 */
    val blocking: Boolean get() = level == PreflightLevel.FOREIGN_LAYOUT

    /** 是否值得弹一次「建议换子目录」。已经是澜阅自己的目录时不要打扰用户。 */
    val shouldSuggestSubdir: Boolean
        get() = level == PreflightLevel.FOREIGN_FILES ||
            (rootSuspected && level != PreflightLevel.READY)
}

/**
 * 预检需要的最小远端能力。
 *
 * 抽成接口是为了两件事：纯 JVM 单测可以完全脱离网络（[WebDavTransport] 需要 OkHttp），
 * 以及让「不支持 PROPFIND 时退化为按文件名探测」这条分支能被直接测到。
 */
interface PreflightRemote {

    /** 列目录；服务端不支持时返回 `null`。 */
    fun list(path: String): List<String>?

    /** 读取文件内容；不存在返回 `null`。 */
    fun read(path: String): ByteArray?
}

/**
 * L1-3：同步前的根目录预检。
 *
 * ## 为什么需要
 *
 * 改造前澜阅只往云端写一个 `lanread-backup.json`，就算用户配的是网盘根目录，
 * 也只是多一个文件。L1-2 之后云端会多出一个 `manifest.json` 和一个 `data/` 目录，
 * 这时候「用户把地址填成了网盘根目录」就从「有点脏」变成「会互相覆盖」：
 *
 * - 另一个同样用分片 JSON 的应用（或另一个澜阅账号）也在根目录放了 `manifest.json`，
 *   两边会轮流把对方的清单覆盖掉，症状是「同步成功但书没了」；
 * - 根目录下通常是照片、文档，`data/` 这种通用名字很容易撞车。
 *
 * 所以同步前先看一眼这个目录：能不能用、要不要劝用户换个专用子目录。
 * 判断口径刻意保守 —— **只有确认对方 manifest 不是澜阅的才阻断**，
 * 其余情况只给建议，因为澜阅没有资格替用户判断他的网盘该怎么组织。
 *
 * ## 不做什么
 *
 * 不自动改 URL。预检只是只读探测，改地址是用户的选择（见 [shouldSuggestSubdir]）；
 * 自动把 `/dav` 改成 `/dav/LanRead` 会让已有的旧数据「凭空消失」——
 * 用户的备份还在旧路径上，只是新地址看不到。
 */
object WebDavPreflight {

    /** 建议的子目录名。和 App 品牌一致，避免 `data`/`backup` 这类通用名二次撞车。 */
    const val SUBDIR = "LanRead"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 由当前地址派生建议地址。
     *
     * 已经以 `LanRead` 结尾就原样返回 —— 用户多半已经按提示改过了，
     * 再叠一层 `/LanRead/LanRead` 会很难看。
     */
    fun suggestSubdir(serverUrl: String): String {
        val base = serverUrl.trim().trimEnd('/')
        val tail = base.substringAfterLast('/')
        return if (tail.equals(SUBDIR, ignoreCase = true)) base else "$base/$SUBDIR"
    }

    /** path 为空（`https://dav.example.com/`）基本就是网盘根目录。 */
    fun looksLikeRoot(serverUrl: String): Boolean {
        val path = runCatching { java.net.URI(serverUrl.trim()).path.orEmpty() }.getOrDefault("")
        return path.trim('/').isEmpty()
    }

    /**
     * 探测配置的 WebDAV 目录。
     *
     * @throws WebDavException 鉴权失败或网络错误。这些必须让用户知道，不能当成「目录为空」。
     */
    fun check(serverUrl: String, remote: PreflightRemote): PreflightReport {
        val suggested = suggestSubdir(serverUrl)
        val root = looksLikeRoot(serverUrl)
        val entries = remote.list("")

        if (entries == null) return checkWithoutListing(remote, suggested, root)

        val manifestListed = entries.contains(BackupLayout.MANIFEST)
        val manifestBytes = if (manifestListed) remote.read(BackupLayout.MANIFEST) else null

        if (manifestListed && manifestBytes == null) {
            // 列得出来却读不到：多半是另一台设备正在这一刻删改清单。
            // 不能当 READY（可能覆盖即将写回的对方清单），也不值得阻断（重试一次大概率就好了）。
            return PreflightReport(
                level = PreflightLevel.UNKNOWN,
                entries = entries.filterNot { isOwned(it) },
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "目录里能列出 manifest.json，但读不到内容（可能正被其它设备改动）。" +
                    "请稍后重试预检。",
            )
        }

        if (manifestBytes != null) {
            val owner = manifestOwner(manifestBytes)
            if (owner != BackupLayout.APP_NAME) {
                return PreflightReport(
                    level = PreflightLevel.FOREIGN_LAYOUT,
                    entries = entries,
                    suggestedUrl = suggested,
                    rootSuspected = root,
                    message = "这个目录里的 manifest.json 属于其它应用（app=${owner ?: "无法识别"}）。" +
                        "继续同步会把对方的分片改成澜阅的格式，导致对方数据不可用。" +
                        "请把 WebDAV 地址改到专用子目录后再同步，例如：$suggested",
                )
            }
        }

        if (entries.isEmpty()) {
            return PreflightReport(
                level = PreflightLevel.EMPTY,
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "目录是空的，可以直接用作同步目录。",
            )
        }

        val foreign = entries.filterNot { isOwned(it) }
        val hasLanReadData = manifestBytes != null ||
            entries.contains(BackupLayout.LEGACY) ||
            entries.contains("data")

        // 只有旧版整库、还没有新布局：能直接用，但要明确告诉用户「会迁移」，
        // 否则用户看到目录里凭空多出 manifest.json 和 data/ 会以为同步出了问题。
        if (manifestBytes == null &&
            entries.contains(BackupLayout.LEGACY) &&
            entries.none { it == "data" || it.startsWith("data/") }
        ) {
            return PreflightReport(
                level = PreflightLevel.READY,
                entries = foreign,
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "目录里有旧版整库备份，首次同步会把它迁移成新布局。",
            )
        }

        if (foreign.isNotEmpty() && !hasLanReadData) {
            return PreflightReport(
                level = PreflightLevel.FOREIGN_FILES,
                entries = foreign,
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "这个目录里还有 ${foreign.size} 个与澜阅无关的文件" +
                    "（${foreign.take(3).joinToString("、")}${if (foreign.size > 3) " 等" else ""}）。" +
                    "澜阅会在这里新建 ${BackupLayout.MANIFEST} 和 data/ 目录，" +
                    "建议改用专用子目录：$suggested",
            )
        }

        if (foreign.isNotEmpty()) {
            // 已经有澜阅数据了：这些外来文件是邻居，不是威胁。这时候劝人换目录，
            // 等于让已有的备份「凭空消失」，比不提示危险得多。
            return PreflightReport(
                level = PreflightLevel.READY,
                entries = foreign,
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "目录里是澜阅自己的备份，可以直接同步" +
                    "（同目录还有 ${foreign.size} 个其它文件，不影响）。",
            )
        }

        return PreflightReport(
            level = PreflightLevel.READY,
            suggestedUrl = suggested,
            rootSuspected = root,
            message = "目录里是澜阅自己的备份，可以直接同步。",
        )
    }

    /**
     * 服务端不支持 PROPFIND 时的退化路径。
     *
     * 只能按文件名探测：能看到 `manifest.json` 就判归属，能看到 `lanread-backup.json`
     * 就当是老版本留下的；两者都没有就什么也证明不了，交给用户。
     * 这条路径下 `entries` 永远是空的 —— 不是「没有外来文件」，而是「根本看不到」。
     */
    private fun checkWithoutListing(
        remote: PreflightRemote,
        suggested: String,
        root: Boolean,
    ): PreflightReport {
        val manifestBytes = remote.read(BackupLayout.MANIFEST)
        if (manifestBytes != null) {
            val owner = manifestOwner(manifestBytes)
            if (owner == BackupLayout.APP_NAME) {
                return PreflightReport(
                    level = PreflightLevel.READY,
                    suggestedUrl = suggested,
                    rootSuspected = root,
                    message = "目录里是澜阅自己的备份，可以直接同步。",
                )
            }
            return PreflightReport(
                level = PreflightLevel.FOREIGN_LAYOUT,
                entries = listOf(BackupLayout.MANIFEST),
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "这个目录里的 manifest.json 属于其它应用（app=${owner ?: "无法识别"}），" +
                    "继续同步会覆盖对方的文件。请改用专用子目录，例如：$suggested",
            )
        }

        if (remote.read(BackupLayout.LEGACY) != null) {
            return PreflightReport(
                level = PreflightLevel.READY,
                suggestedUrl = suggested,
                rootSuspected = root,
                message = "目录里有旧版整库备份，首次同步会把它迁移成新布局。",
            )
        }

        return PreflightReport(
            level = PreflightLevel.UNKNOWN,
            suggestedUrl = suggested,
            rootSuspected = root,
            message = "网盘不支持列目录，无法确认这个目录里还有什么。" +
                if (root) {
                    "当前地址看起来是网盘根目录，建议改用专用子目录：$suggested"
                } else {
                    "首次同步会在该地址下新建 ${BackupLayout.MANIFEST} 和 data/ 目录。"
                },
        )
    }

    /** 澜阅自己的路径：清单、旧版整库、`data/` 及其下所有分片。 */
    private fun isOwned(path: String): Boolean =
        path == BackupLayout.MANIFEST ||
            path == BackupLayout.LEGACY ||
            path == "data" ||
            path.startsWith("data/")

    /** 读出清单里的 `app` 字段；解析不了返回 null，由调用方当作「不是澜阅」。 */
    private fun manifestOwner(bytes: ByteArray): String? = try {
        json.decodeFromString(BackupManifest.serializer(), String(bytes, Charsets.UTF_8)).app
    } catch (e: Exception) {
        null
    }
}

/**
 * [PreflightRemote] 的 WebDAV 实现。
 *
 * 只读：`list` 走 PROPFIND，`read` 走 GET。不存在时返回 `null` 而不是抛异常 ——
 * 「没有 manifest」在预检里是正常状态（空目录、老版本目录都是这样）。
 */
class WebDavPreflightRemote(private val transport: WebDavTransport) : PreflightRemote {

    override fun list(path: String): List<String>? = transport.propfind(path)

    override fun read(path: String): ByteArray? {
        transport.execute(transport.newRequest(path).get().build()).use { response ->
            return when (response.code) {
                200 -> response.body?.bytes()
                404 -> null
                401, 403 -> throw WebDavException(
                    "网盘鉴权失败（HTTP ${response.code}），请检查账号或应用密码",
                )
                else -> throw WebDavException("读取 $path 失败（HTTP ${response.code}）")
            }
        }
    }
}
