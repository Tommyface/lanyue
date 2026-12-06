package io.lanread.app.sync

import android.content.Context
import io.lanread.app.data.BookEntity
import io.lanread.app.data.SourceEntity
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 本地墓碑存储的最小接口。
 *
 * 抽成接口的理由与 [IncrementalBaselineStore] 一致：引擎要能在纯 JVM 单测里
 * 用内存 fake 跑完「删除传播」全流程，不必为了一个 JSON 文件搭 Robolectric。
 */
interface TombstoneStore {

    fun load(): TombstoneSet

    fun save(tombstones: TombstoneSet)
}

/** 什么都没记住的实现。默认注入它，L2-2 及以前的测试与行为因此完全不变。 */
object NoTombstoneStore : TombstoneStore {

    override fun load(): TombstoneSet = TombstoneSet.EMPTY

    override fun save(tombstones: TombstoneSet) = Unit
}

/**
 * 文件版墓碑存储：`filesDir/sync-tombstones.json`。
 *
 * 为什么不放 SharedPreferences：墓碑会涨到几千条（每条几十字节），
 * 每次同步都要整份读写，放 prefs 里会让 `lanread_sync.xml` 变得没法看，
 * 也不方便用户排查「为什么这本书一直被删」。独立 JSON 文件既能 `.cat` 又能备份。
 */
class FileTombstoneStore(private val file: File) : TombstoneStore {

    override fun load(): TombstoneSet = TombstoneFiles.load(file)

    override fun save(tombstones: TombstoneSet) = TombstoneFiles.save(file, tombstones)
}

/**
 * 墓碑文件的读写。**任何异常都不允许把同步拖垮**：
 * 读坏了当作「没有墓碑」（最多多合并一次、少传播一次删除），
 * 写失败只影响下一轮，不影响本轮已经推上去的结果。
 */
internal object TombstoneFiles {

    private const val NAME = "tombstones"

    fun load(file: File): TombstoneSet {
        return runCatching {
            if (!file.exists()) return TombstoneSet.EMPTY
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) return TombstoneSet.EMPTY
            val part = json.decodeFromString(TombstonesPart.serializer(), text)
            if (part.app != BackupLayout.APP_NAME) return TombstoneSet.EMPTY
            TombstoneSet.of(part.items)
        }.getOrDefault(TombstoneSet.EMPTY)
    }

    fun save(file: File, tombstones: TombstoneSet) {
        runCatching {
            if (tombstones.isEmpty) {
                // 清空时删文件而不是写一个空数组：避免「空分片」这种需要额外语义的状态
                if (file.exists()) file.delete()
                return
            }
            val part = TombstonesPart(items = tombstones.items)
            val text = json.encodeToString(
                TombstonesPart.serializer(),
                part.copy(items = part.items.sortedWith(compareBy({ it.kind }, { it.key }))),
            )
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            // 先写临时文件再 rename：写到一半被杀进程不会留下半份坏 JSON
            val tmp = File(parent, "$NAME-${System.nanoTime()}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
}

/**
 * 业务层删除入口的记账器（L2-3 的可选接入点）。
 *
 * 为什么同步时已经能靠基线差分检出删除，还要提供这个：
 *
 * 1. **删除比同步更早发生**。用户删完书、手机就关机了，删除可能永远进不了云端；
 *    在删除发生的瞬间记账，下一轮同步一定能带上。
 * 2. **差分需要可信基线**。从未成功同步过的设备（新装、清过数据）没有基线，
 *    差分不敢判断「少了谁」，只能靠这里的显式记账。
 * 3. **能带上书名**。差分只知道「这个键消失了」，UI 只能说「删除 2 本」；
 *    记账知道删的是《xx》，冲突/历史页能直接点名。
 *
 * 接入方式见 `L2-3-墓碑删除传播说明.md`：在 `BookRepository` / `SourceRepository`
 * 的 delete 方法里各加一行，不需要改同步引擎。
 */
object TombstoneRecorder {

    /** 记一批被删掉的书。 */
    fun booksDeleted(
        context: Context,
        books: List<BookEntity>,
        now: Long = System.currentTimeMillis(),
    ): TombstoneSet {
        if (books.isEmpty()) return TombstoneStoreHandle.load(context)
        val store = TombstoneStoreHandle.of(context)
        val current = store.load()
        val added = books.map { TombstoneRules.bookTombstone(it, now, device = DeviceIds.value(context)) }
        val next = current.merge(TombstoneSet.of(added)).prune(now)
        store.save(next)
        return next
    }

    /** 记一批被删掉的书源。 */
    fun sourcesDeleted(
        context: Context,
        sources: List<SourceEntity>,
        now: Long = System.currentTimeMillis(),
    ): TombstoneSet {
        if (sources.isEmpty()) return TombstoneStoreHandle.load(context)
        val store = TombstoneStoreHandle.of(context)
        val current = store.load()
        val added = sources.map {
            TombstoneRules.sourceTombstone(it.url, it.name, now, device = DeviceIds.value(context))
        }
        val next = current.merge(TombstoneSet.of(added)).prune(now)
        store.save(next)
        return next
    }

    /**
     * 书源重新加回时调用（L2-5）。
     *
     * 注意**不能**像早期实现那样直接把条目删掉：那只让本机不再压制，
     * 云端和别的设备手里的删除记录还在，下一轮同步照样把源删回去。
     * 现在翻成一条带时间的恢复记录，让它能传播、能盖过原删除。
     *
     * 书不需要这个入口：`addedAt` 已经表达了「重新出生」，墓碑一比就自动失效。
     */
    fun sourceRestored(context: Context, url: String, now: Long = System.currentTimeMillis()): TombstoneSet {
        val store = TombstoneStoreHandle.of(context)
        val current = store.load()
        val next = current.restoreSources(listOf(url), at = now, device = DeviceIds.value(context)).prune(now)
        if (next != current) store.save(next)
        return next
    }

    /** 供设置页「重置同步」类操作复用：清空墓碑等于「让云端重新做一次全量合并」。 */
    fun clear(context: Context) {
        TombstoneStoreHandle.of(context).save(TombstoneSet.EMPTY)
    }
}

/** Context → 墓碑存储的单例入口，保证同步与业务层用的是同一个文件。 */
object TombstoneStoreHandle {

    fun of(context: Context): TombstoneStore =
        FileTombstoneStore(File(context.applicationContext.filesDir, FILE_NAME))

    fun load(context: Context): TombstoneSet = of(context).load()

    const val FILE_NAME = "sync-tombstones.json"
}

/**
 * 设备标识。
 *
 * 只出现在墓碑的 `device` 字段里，用于回答「这几本书是哪台设备删的」。
 * 不参与任何裁决 —— 一旦让设备 id 参与冲突判断，就会退化成「谁最后写谁赢」，
 * 那正是 L1-1 要避免的。
 */
object DeviceIds {

    private const val PREFS = "lanread_sync"
    private const val KEY = "syncDeviceId"

    fun value(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY, null)
        if (!cached.isNullOrBlank()) return cached
        val id = buildString {
            append(android.os.Build.MODEL?.take(12)?.replace(' ', '-') ?: "device")
            append('-')
            append((System.currentTimeMillis() and 0xffffff).toString(16))
        }
        prefs.edit().putString(KEY, id).apply()
        return id
    }
}
