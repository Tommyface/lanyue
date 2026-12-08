package io.lanread.app.source

import androidx.room.withTransaction
import io.lanread.app.data.AppDatabase
import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookGroupEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.data.SourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * schema 2: adds replace rules and per-book source-switch progress mapping.
 * New fields default to null so backup files from schema 1 (without them) still import.
 */
@Serializable
data class BackupData(
    val app: String = "LanRead",
    val schema: Int = 3,
    val exportedAt: Long,
    val books: List<BookEntity>,
    val sources: List<SourceEntity>,
    val replaceRules: List<ReplaceRuleEntity> = emptyList(),
    val bookSourceRefs: List<BookSourceRefEntity> = emptyList(),
    val groups: List<BookGroupEntity> = emptyList()
)

/** 书架 / 书源 / 进度 / 替换规则 / 换源进度的 JSON 备份导出与恢复（覆盖式） */
class BackupRepository(private val db: AppDatabase) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    suspend fun exportText(): String = withContext(Dispatchers.IO) {
        val data = BackupData(
            exportedAt = System.currentTimeMillis(),
            books = db.bookDao().allBooks(),
            sources = db.sourceDao().allSources(),
            replaceRules = db.replaceRuleDao().allOrdered(),
            bookSourceRefs = db.bookSourceRefDao().all(),
            groups = db.bookGroupDao().allOrdered()
        )
        json.encodeToString(BackupData.serializer(), data)
    }

    /** 恢复（覆盖式）：返回 (书架条数, 书源条数)；解析失败抛异常。
     *  Book/row ids are regenerated on import, so source-switch refs are remapped
     *  from old ids to the newly inserted ones by insertion order. */
    suspend fun importText(text: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val data = json.decodeFromString(BackupData.serializer(), text)
        if (data.app != "LanRead") {
            throw IllegalArgumentException("不是澜阅的备份文件（app=${data.app}）")
        }
        // v0.4.65：整段导入放进一个事务——旧实现先 clear 再逐条 insert，
        // 中途任何一条失败（字段超长、磁盘满、进程被杀）都会留下"清空后只恢复一半"
        // 的残缺书架。Room 的 withTransaction 在异常时整体回滚，导入前数据原样保留。
        var bookCount = 0
        var sourceCount = 0
        db.withTransaction {
            db.bookDao().clear()
            db.sourceDao().clear()
            // schema 3: groups first so book groupId values can be remapped to regenerated ids.
            db.bookGroupDao().clear()
            val groupIdMap = HashMap<Long, Long>()
            for (g in data.groups) {
                groupIdMap[g.id] = db.bookGroupDao().insert(g.copy(id = 0))
            }
            // Insert one by one to capture the regenerated ids for ref remapping.
            val bookIdMap = HashMap<Long, Long>()
            for (b in data.books) {
                val newId = db.bookDao().insert(b.copy(id = 0, groupId = groupIdMap[b.groupId] ?: 0L))
                bookIdMap[b.id] = newId
            }
            val sourceIdMap = HashMap<Long, Long>()
            for (s in data.sources) {
                sourceIdMap[s.id] = db.sourceDao().insert(s.copy(id = 0))
            }
            // schema 2 sections are optional: older backup files simply omit them.
            db.replaceRuleDao().clear()
            if (data.replaceRules.isNotEmpty()) {
                for (r in data.replaceRules) {
                    db.replaceRuleDao().insert(r.copy(id = 0))
                }
            }
            db.bookSourceRefDao().deleteAll()
            val refs = data.bookSourceRefs.mapNotNull { ref ->
                val bookId = bookIdMap[ref.bookId] ?: return@mapNotNull null
                val sourceId = sourceIdMap[ref.sourceId] ?: return@mapNotNull null
                ref.copy(id = 0, bookId = bookId, sourceId = sourceId)
            }
            for (ref in refs) db.bookSourceRefDao().insert(ref)
            bookCount = data.books.size
            sourceCount = data.sources.size
        }
        bookCount to sourceCount
    }
}
