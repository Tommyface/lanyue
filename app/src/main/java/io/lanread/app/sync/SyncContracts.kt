package io.lanread.app.sync

import io.lanread.app.source.BackupRepository

/**
 * 同步链路共用的契约：错误类型、动作枚举、以及引擎与传输/本地库之间的两个最小接口。
 *
 * L2-9 清理说明：本文件原先叫 `BackupSyncEngine.kt`，同时装着整库单文件同步引擎
 * `BackupSyncEngine`（L1-1）及其基线/远端/本地抽象。L2-8 接线后生产入口已全部切到
 * [IncrementalBackupSyncer]（分片增量 + manifest + 墓碑 + 冲突裁决），整库引擎再无调用方，
 * 于 L2-9 整体移除，只把仍被生产代码引用的契约留在这里：
 *
 * - [SyncFormatException]：被 `WebDavStore`、`Tombstone`、`BackupLayout`、增量引擎等共用；
 * - [SyncAction]：被 `SyncResult`、`SyncHistory`、`SyncHistoryPresenter` 共用；
 * - [RemoteBackup]：`WebDavClient` / `WebDavStore` 的实现目标；
 * - [LocalBackup] / [RepositoryLocalBackup]：增量同步与单测 fake 共用。
 */
class SyncFormatException(message: String) : IllegalStateException(message)

/** 同步动作，结果 UI（[SyncResult]、历史记录、通知）都按这个分支渲染。 */
enum class SyncAction { CREATED, UPLOADED, PULLED, MERGED, NO_CHANGE }

/**
 * 远端读写的最小接口。
 *
 * 抽这一层的目的与 [LocalBackup] 相同：所有分支都能在单测里用内存 fake 覆盖，
 * 不必为每条分支准备一整套 MockWebServer 响应序列。
 * 生产实现是 [WebDavClient]，它自己的 HTTP 细节由 WebDavClientTest 单独覆盖。
 */
interface RemoteBackup {
    fun fetch(): RemoteFile

    fun upload(bytes: ByteArray, ifMatch: String? = null, createOnly: Boolean = false): PutResult
}

/**
 * 本地库读写的最小接口。
 *
 * 引擎只依赖这两件事，好处是整条同步流程都能用 fake 在纯 JVM 单测里跑完，
 * 不需要 Robolectric 和真实 Room。生产环境用 [RepositoryLocalBackup] 包一层现有的
 * `BackupRepository`。
 */
interface LocalBackup {
    suspend fun exportText(): String

    suspend fun importText(text: String)
}

/** 把澜阅现有的 `BackupRepository` 接到 [LocalBackup] 上，不需要改 `Backup.kt`。 */
class RepositoryLocalBackup(
    private val repository: BackupRepository,
) : LocalBackup {
    override suspend fun exportText(): String = repository.exportText()

    override suspend fun importText(text: String) {
        repository.importText(text)
    }
}
