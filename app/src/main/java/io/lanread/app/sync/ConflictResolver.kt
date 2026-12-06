package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity

/**
 * L2-1：一条冲突被裁决后，要往本地库里写什么。
 *
 * 只描述「写哪个字段、写成什么值」，不带数据库、不带 Context ——
 * 这样这份决策逻辑可以在纯 JVM 单测里跑，Android 那层只负责执行。
 *
 * 刻意用 `sealed`：将来加冲突类别时编译器会强制所有 `when` 补分支，
 * 不会出现「新类别静默不处理」。
 */
sealed class ResolvePlan {

    /** 书名分歧：只改书名，不碰进度。 */
    data class BookTitle(
        /** [BackupMerger.bookKey] 的结果（`type|uri` 形式），用它定位本地那本书。 */
        val mergeKey: String,
        val title: String,
    ) : ResolvePlan()

    /** 书源定义分歧：整段 json 换掉，name/group 随所选一侧一起走。 */
    data class SourceDef(
        val url: String,
        val name: String,
        val group: String,
        val json: String,
    ) : ResolvePlan()

    /**
     * L2-4：删除 vs 进度冲突。
     *
     * @param deleteLocal true = 用户确认「按云端删除」，要把本地这本书连同换源进度一起删；
     *   false = 用户选「保留这本书」，本地库**不用改**（书本来就在），
     *   撤销墓碑由引擎按已保存的裁决完成，这里只负责把裁决落盘。
     */
    data class BookDeletion(
        val mergeKey: String,
        val deleteLocal: Boolean,
    ) : ResolvePlan()
}

/**
 * 把「用户点了哪个按钮」翻译成「写库计划 + 待保存裁决」。
 *
 * ## 为什么从副本记录取值，而不是从当前数据库取值
 *
 * 这是 L2-1 最容易踩错的地方。合并器默认会挑一方胜出：书名冲突默认取进度较新一方的名字，
 * 书源冲突默认保留本地。也就是说**输掉的那一方的值在合并完成后就不在数据库里了**，
 * 只留在冲突副本的 `localRecord` / `remoteRecord` 里。
 *
 * 用户此时点「保留云端」，要的正是「把我这边被覆盖掉的那个值找回来」。
 * 若从当前库读本地值，读到的其实是胜出方 —— 用户点了按钮却发现什么都没变。
 * 所以本地目标值一律取自副本记录。
 */
object ConflictResolver {

    /** 这条冲突没法自动应用。文案直接可展示，调用方不必再包装。 */
    class UnresolvableException(message: String) : Exception(message)

    /**
     * 一次裁决的产物。
     *
     * [decision] 必须保存，它是「下一轮别再报同一处分歧」的唯一依据；
     * [plan] 为 null 表示两端值本来就相同（本机已无分歧），只剩保存裁决这一步。
     */
    data class Resolved(
        val decision: ConflictDecision,
        val plan: ResolvePlan?,
        /** 可直接展示的中文结果，如「已在本机保留本地书名《三体》」。 */
        val message: String,
    )

    /**
     * @param syncId 冲突所在的同步 id，只用于诊断（记录「这个选择是哪一轮留下的」）。
     * @throws UnresolvableException 记录来自旧版本没有 key，或两端记录无法解析。
     */
    fun resolve(conflict: SyncConflict, choice: ConflictChoice, syncId: String, now: Long): Resolved {
        if (conflict.key.isBlank()) {
            throw UnresolvableException(
                "这条冲突来自旧版本记录，没有稳定标识。请先同步一次让冲突重新记录，再来选择。",
            )
        }
        val fingerprints = ConflictFingerprint.of(conflict)
            ?: throw UnresolvableException("这条冲突缺少可解析的两端记录，无法自动应用，请查看副本后手动处理。")

        val decision = ConflictDecision(
            key = conflict.key,
            choice = choice,
            localFingerprint = fingerprints.first,
            remoteFingerprint = fingerprints.second,
            decidedAt = now,
            syncId = syncId,
            summary = conflict.summary,
        )

        return when (conflict.kind) {
            SyncConflictKind.BOOK_TITLE -> resolveBookTitle(conflict, choice, decision)
            SyncConflictKind.SOURCE_DEF -> resolveSourceDef(conflict, choice, decision)
            SyncConflictKind.DELETE_PROGRESS -> resolveDeleteProgress(conflict, choice, decision)
        }
    }

    /**
     * L2-4：删除 vs 进度冲突。
     *
     * 与另外两类不同，这里不改任何「字段」：选择的结果是「这本书还在不在」。
     * 「保留这本书」什么都不用写库（书本来就在书架上），真正要做的是让引擎别再删它 ——
     * 那一步由保存下来的裁决承担（[DeletionProgressGuard.evaluate] 读到 KEEP_LOCAL 就撤销墓碑）。
     */
    private fun resolveDeleteProgress(
        conflict: SyncConflict,
        choice: ConflictChoice,
        decision: ConflictDecision,
    ): Resolved {
        val local = ConflictFingerprint.bookRecord(conflict.localRecord)
            ?: throw UnresolvableException("读不到本机这一侧的书籍记录，无法应用选择。")
        val stamp = ConflictFingerprint.deletionRecord(conflict.remoteRecord)
            ?: throw UnresolvableException("读不到云端的删除记录，无法应用选择。")
        val mergeKey = BackupMerger.bookKey(local)
            .ifBlank { SyncConflict.mergeKeyOfDeletion(conflict.key) }
        if (mergeKey.isBlank()) {
            throw UnresolvableException("这本书缺少稳定的判重键，无法应用选择。")
        }

        val title = local.title.trim().ifBlank { "未命名" }
        return if (choice == ConflictChoice.KEEP_LOCAL) {
            Resolved(
                decision = decision,
                plan = ResolvePlan.BookDeletion(mergeKey = mergeKey, deleteLocal = false),
                message = "已保留《$title》，本机阅读进度不受影响",
            )
        } else {
            Resolved(
                decision = decision,
                plan = ResolvePlan.BookDeletion(mergeKey = mergeKey, deleteLocal = true),
                // 删除时间是云端墓碑给的：文案带上时间点，用户能确认自己删的是哪一次
                message = "已按云端删除《$title》（删除于 ${stamp.deletedAt}）",
            )
        }
    }

    private fun resolveBookTitle(
        conflict: SyncConflict,
        choice: ConflictChoice,
        decision: ConflictDecision,
    ): Resolved {
        val local = ConflictFingerprint.bookRecord(conflict.localRecord)
            ?: throw UnresolvableException("读不到本地那一侧的书籍记录，无法应用选择。")
        val remote = ConflictFingerprint.bookRecord(conflict.remoteRecord)
            ?: throw UnresolvableException("读不到云端那一侧的书籍记录，无法应用选择。")

        val pick = pickSide(choice, local.title, remote.title)
        val where = sideLabel(choice)
        val message = "已在本机保留${where}书名《${pick.trim()}》"
        if (local.title.trim() == remote.title.trim()) {
            // 两端早就一样了（比如上一轮合并刚好收敛），不需要再写库
            return Resolved(decision = decision, plan = null, message = "两端书名已经一致，无需改动")
        }
        return Resolved(
            decision = decision,
            plan = ResolvePlan.BookTitle(mergeKey = mergeKeyOf(conflict.key), title = pick),
            message = message,
        )
    }

    private fun resolveSourceDef(
        conflict: SyncConflict,
        choice: ConflictChoice,
        decision: ConflictDecision,
    ): Resolved {
        val local = ConflictFingerprint.sourceRecord(conflict.localRecord)
            ?: throw UnresolvableException("读不到本地那一侧的书源记录，无法应用选择。")
        val remote = ConflictFingerprint.sourceRecord(conflict.remoteRecord)
            ?: throw UnresolvableException("读不到云端那一侧的书源记录，无法应用选择。")

        val pick: SourceEntity = if (choice == ConflictChoice.KEEP_LOCAL) local else remote
        val where = sideLabel(choice)
        val name = pick.name.trim().ifBlank { local.name.trim().ifBlank { remote.name.trim() } }
        if (local.json.trim() == remote.json.trim()) {
            return Resolved(decision = decision, plan = null, message = "两端书源定义已经一致，无需改动")
        }
        return Resolved(
            decision = decision,
            plan = ResolvePlan.SourceDef(
                url = pick.url.trim().ifBlank { local.url.trim().ifBlank { remote.url.trim() } },
                name = pick.name,
                group = pick.group,
                json = pick.json,
            ),
            message = "已在本机保留${where}书源定义「$name」",
        )
    }

    private fun pickSide(choice: ConflictChoice, local: String, remote: String): String =
        if (choice == ConflictChoice.KEEP_LOCAL) local else remote

    private fun sideLabel(choice: ConflictChoice): String =
        if (choice == ConflictChoice.KEEP_LOCAL) "本地" else "云端"

    /** `book|type|uri` → `type|uri`，与 [SyncConflict.bookKey] 互为逆运算。 */
    internal fun mergeKeyOf(conflictKey: String): String =
        conflictKey.removePrefix("book|")
}
