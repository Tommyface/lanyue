package io.lanread.app.sync

import io.lanread.app.data.BookEntity
import io.lanread.app.source.BackupData

/**
 * 从「本地基线」与「当前本地库」的差集里，找出**本机删掉了什么**。
 *
 * ## 为什么差分必须存在
 *
 * 显式记账（[TombstoneRecorder]）只有在每个删除入口都记得调用时才有效。
 * 现实中删除可能来自：长按删除、批量管理、清空分组、导入时覆盖、数据库迁移脚本……
 * 漏掉任何一个入口，删除就永远不会传播，用户会看到「这台删了、那台还在」。
 *
 * 差分是**兜底**：只要上次同步成功时这本书还在、这次不在了，就一定是被删了，
 * 与它从哪个入口被删无关。
 *
 * ## 为什么必须有熔断
 *
 * 差分有个致命的反向风险：本地库被清空（数据库损坏、迁移失败、用户手动清数据）时，
 * 「消失的条目」就是整个书架。如果照单生成墓碑，一次同步会把云端和所有设备的书删光。
 * 所以超过 [TombstonePolicy.guardLimit] 就**中止同步并报错**，让人先确认
 * 「我确实要删掉这么多」。宁可不同步，也不能自动清库。
 */
object TombstoneDiff {

    /**
     * @param previousKeys 上次成功同步时的书键集合（来自基线）。
     * @param currentBooks 本次本地库里的书。
     * @return 新增墓碑（`label` 为空：差分只知道键，不知道书名）。
     */
    fun detectBooks(
        previousKeys: Collection<String>,
        currentBooks: Collection<BookEntity>,
        now: Long,
        device: String = "",
    ): List<Tombstone> {
        if (previousKeys.isEmpty()) return emptyList()
        val alive = currentBooks.mapTo(HashSet()) { TombstoneRules.bookKey(it) }
        return previousKeys.asSequence()
            .filter { it.isNotBlank() && it !in alive }
            .distinct()
            .sorted()
            .map { Tombstone(TombstoneKind.BOOK, it, now, device) }
            .toList()
    }

    /** 书源差分：按 url 判定。 */
    fun detectSources(
        previousKeys: Collection<String>,
        currentUrls: Collection<String>,
        now: Long,
        device: String = "",
    ): List<Tombstone> {
        if (previousKeys.isEmpty()) return emptyList()
        val alive = currentUrls.mapTo(HashSet()) { TombstoneRules.sourceKey(it) }
        return previousKeys.asSequence()
            .map { TombstoneRules.sourceKey(it) }
            .filter { it.isNotEmpty() && it !in alive }
            .distinct()
            .sorted()
            .map { Tombstone(TombstoneKind.SOURCE, it, now, device) }
            .toList()
    }

    /**
     * 删除熔断。
     *
     * @param previousCount 上次成功同步时的实体总数。
     * @param removedCount 本次差分检出的删除数。
     * @return 超限时返回可直接展示的中文原因，未超限返回 null。
     */
    fun guardMessage(previousCount: Int, removedCount: Int): String? {
        if (removedCount <= 0) return null
        val limit = TombstonePolicy.guardLimit(previousCount)
        if (removedCount <= limit) return null
        return "本机书架较上次同步少了 $removedCount 项（阈值 $limit），疑似数据被清空或数据库异常，" +
            "已中止同步且不会把删除同步到云端。若确实要删这么多，请先在设置里清除同步基线后重新同步"
    }
}

/**
 * 按墓碑裁剪一份整库。
 *
 * 裁剪放在**合并之前**，好处是 [BackupMerger] 一行都不用改：
 * 两端数据里被墓碑压制过的实体已经不存在，「并集」自然也就带不回它们。
 * 这比在合并内部到处插判断要安全得多 —— 合并是同步里最复杂、最不该再动的部分。
 */
object TombstonePruner {

    data class Result(
        val data: BackupData,
        /** 本次真正被墓碑删掉的书数（裁剪前 - 裁剪后）。 */
        val removedBooks: Int = 0,
        /** 本次真正被墓碑删掉的书源数。 */
        val removedSources: Int = 0,
        /** 因书被删而一起清掉的换源进度条数。 */
        val removedRefs: Int = 0,
    ) {
        val changed: Boolean get() = removedBooks > 0 || removedSources > 0 || removedRefs > 0

        val removedEntities: Int get() = removedBooks + removedSources
    }

    fun prune(data: BackupData, tombstones: TombstoneSet): Result {
        if (tombstones.isEmpty) return Result(data)

        val removedUri = HashSet<String>()
        val books = ArrayList<BookEntity>(data.books.size)
        for (book in data.books) {
            if (TombstoneRules.isBookDeleted(tombstones, book)) {
                val uri = book.uri.trim()
                if (uri.isNotEmpty()) removedUri.add(uri)
            } else {
                books.add(book)
            }
        }

        val sources = data.sources.filterNot { TombstoneRules.isSourceDeleted(tombstones, it.url) }

        // 换源进度挂在书上：书没了，指向它的进度也必须一起清，
        // 否则下次导入会留下指向不存在书籍的孤儿记录（L1-2 的分片校验会把它当成脏数据）。
        val refs = if (removedUri.isEmpty()) {
            data.bookSourceRefs
        } else {
            data.bookSourceRefs.filterNot { it.bookUrl.trim() in removedUri }
        }

        val removedBooks = data.books.size - books.size
        val removedSources = data.sources.size - sources.size
        val removedRefs = data.bookSourceRefs.size - refs.size
        if (removedBooks == 0 && removedSources == 0 && removedRefs == 0) return Result(data)

        return Result(
            data = data.copy(
                books = books,
                sources = sources,
                bookSourceRefs = refs,
            ),
            removedBooks = removedBooks,
            removedSources = removedSources,
            removedRefs = removedRefs,
        )
    }
}
