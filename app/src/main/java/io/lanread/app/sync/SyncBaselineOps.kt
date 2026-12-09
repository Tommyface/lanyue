package io.lanread.app.sync

import io.lanread.app.source.BackupData

/**
 * 同步基线的两侧运算：进同步前「本机删了什么」，同步成功后「基线怎么记」。
 *
 * 从 [IncrementalSyncEngine] 原样搬出，只把 `deviceId()` 与 `clock()` 改为入参。
 * 这两件事都直接决定删除会不会被传播，放在一起看比散落在编排代码里安全。
 */

/** 清单写入结果：etag 用来做 If-Match，hash 用来判断下一轮远端有没有变。 */
internal data class ManifestWrite(val etag: String, val hash: String)

/**
 * 差分：上次同步时还有、这次本地没有的实体 = 本机删掉的。
 *
 * 只在基线带过键集时才做。老基线（L2-2 及以前）没有键集，这一轮如果按
 * 「空集合 = 全都删了」处理，升级后的第一次同步就会清空云端书架 ——
 * 这是这条链路里最危险的一步，所以宁可少传播一轮。
 */
internal fun detectLocalDeletions(
    rawLocalData: BackupData,
    baseline: IncrementalBaseline,
    now: Long,
    device: String,
): TombstoneSet {
    if (!baseline.entityKeysKnown) return TombstoneSet.EMPTY
    val deletedBooks = TombstoneDiff.detectBooks(baseline.bookKeys, rawLocalData.books, now, device)
    val deletedSources = TombstoneDiff.detectSources(
        baseline.sourceKeys,
        rawLocalData.sources.map { it.url },
        now,
        device,
    )
    if (deletedBooks.isEmpty() && deletedSources.isEmpty()) return TombstoneSet.EMPTY

    // 熔断：减少量异常时整轮中止。本地数据一个字节都没动，云端更没动。
    TombstoneDiff.guardMessage(baseline.bookKeys.size, deletedBooks.size)?.let {
        throw WebDavException(it)
    }
    TombstoneDiff.guardMessage(baseline.sourceKeys.size, deletedSources.size)?.let {
        throw WebDavException(it)
    }
    return TombstoneSet.of(deletedBooks + deletedSources)
}

/**
 * 保存基线，连同「这一轮同步成功后库里有哪些实体」。
 *
 * 键集必须跟着 [hashes] 一起在**同一个提交点**落盘：如果只存了分片哈希、键集晚一步写，
 * 上一轮的删除就会被差分重复检出（墓碑幂等，不会出错），但反过来漏写就会永久丢一次删除。
 */
internal fun saveIncrementalBaseline(
    store: IncrementalBaselineStore,
    written: ManifestWrite,
    hashes: Map<String, String>,
    data: BackupData,
    now: Long,
) {
    store.save(
        IncrementalBaseline(
            manifestEtag = written.etag,
            manifestHash = written.hash,
            files = hashes,
            syncedAt = now,
            bookKeys = data.books.map { BackupMerger.bookKey(it) }.distinct().sorted(),
            sourceKeys = data.sources.map { it.url.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted(),
            entityKeysKnown = true,
        ),
    )
}
