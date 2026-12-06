package io.lanread.app.sync

import io.lanread.app.data.AppDatabase

/**
 * L2-1：把 [ResolvePlan] 落到本地 Room 库。
 *
 * 只改被裁决的那一个字段，其它字段一律不动 ——
 * 用户点的是「保留本地书名」，不该顺带把阅读进度、分组、封面也改回当时的快照。
 * 这也是为什么这里用 `copy(字段 = 新值)`，而不是整条替换成副本里的记录。
 *
 * ## 接入前提（一处 DAO 改动）
 *
 * 书名走 `BookDao.update()`（主仓库已有），书源需要 `SourceDao.update()` —— 主仓库当前
 * 只有 `insert` / `setEnabled` / `delete`，所以集成时要补一行：
 *
 * ```kotlin
 * @Update
 * suspend fun update(source: SourceEntity)
 * ```
 *
 * 不用 `delete + insert` 代替：`insert` 会重新分配自增 id，而 `bookSourceRefs.sourceId`
 * 还指着旧 id，书源的换源进度会当场断链。
 */
class LocalConflictApplier(private val db: AppDatabase) {

    /**
     * @return 可直接展示的中文结果。
     * @throws ConflictResolver.UnresolvableException 目标已不在本地库（书被删了、书源被删了）。
     */
    suspend fun apply(plan: ResolvePlan): String = when (plan) {
        is ResolvePlan.BookTitle -> applyBookTitle(plan)
        is ResolvePlan.SourceDef -> applySourceDef(plan)
        is ResolvePlan.BookDeletion -> applyBookDeletion(plan)
    }

    /**
     * L2-4：删除 vs 进度冲突。
     *
     * 「保留这本书」不用写库 —— 书本来就在书架上，只是被墓碑压制着。
     * 真正撤销删除的动作在下一轮同步里由 [DeletionProgressGuard] 按已保存的裁决完成；
     * 这里返回文案就好，绝不能「为了看起来做了点什么」去改 `addedAt` 之类的字段
     * （改了会让墓碑失效，等于绕过裁决机制，用户之后再也看不到这条提示）。
     *
     * 反向的选择要真删：书 + 指向它的换源进度一起删，和墓碑裁剪后的结果保持一致，
     * 否则下一轮导入会留下指向不存在书籍的孤儿 ref。
     */
    private suspend fun applyBookDeletion(plan: ResolvePlan.BookDeletion): String {
        val book = db.bookDao().allBooks().firstOrNull { BackupMerger.bookKey(it) == plan.mergeKey }
        if (book == null) {
            return if (plan.deleteLocal) {
                "这本书已经不在本地书架了，无需删除"
            } else {
                "这本书已经不在本地书架了，没有可保留的进度"
            }
        }
        val title = book.title.trim().ifBlank { "未命名" }
        if (!plan.deleteLocal) {
            return "已保留《$title》，本机阅读进度不受影响（下一轮同步会把删除撤销）"
        }
        db.bookSourceRefDao().deleteByBook(book.id)
        // 章节是本地解析缓存，删书后必须一起清：留着就是一堆指向不存在书籍的孤儿行
        db.bookChapterDao().deleteByBook(book.id)
        db.bookDao().delete(book.id)
        return "已按云端删除《$title》"
    }

    private suspend fun applyBookTitle(plan: ResolvePlan.BookTitle): String {
        // 用合并判重键找书，不用 id：id 是本地自增的，每次 importText 都可能重排
        val book = db.bookDao().allBooks().firstOrNull { BackupMerger.bookKey(it) == plan.mergeKey }
            ?: throw ConflictResolver.UnresolvableException(
                "这本书已经不在本地书架了（可能被删除或改过来源），无法应用这次选择。",
            )
        if (book.title == plan.title) return "书名已经是「${plan.title.trim()}」，无需改动"
        db.bookDao().update(book.copy(title = plan.title))
        return "已在本机把书名改为「${plan.title.trim()}」"
    }

    private suspend fun applySourceDef(plan: ResolvePlan.SourceDef): String {
        val source = db.sourceDao().allSources().firstOrNull { it.url.trim() == plan.url.trim() }
            ?: throw ConflictResolver.UnresolvableException(
                "这个书源已经不在本地了（可能被删除），无法应用这次选择。",
            )
        if (source.json == plan.json) return "书源「${source.name}」的定义已经是所选版本，无需改动"
        db.sourceDao().update(
            source.copy(
                // name/group 跟着所选一侧走，但空值不覆盖已有值 —— 宁可留旧的也别把名字清空
                name = plan.name.ifBlank { source.name },
                group = plan.group.ifBlank { source.group },
                json = plan.json,
            ),
        )
        return "已在本机把书源「${source.name}」的定义改为所选版本"
    }
}
