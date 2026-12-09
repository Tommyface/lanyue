package io.lanread.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val author: String = "",
    val type: Int = 0,              // 0 = local txt, 1 = online
    val uri: String = "",           // local SAF uri or online book url
    val sourceId: Long = 0,
    val sourceName: String = "",
    val coverUrl: String = "",
    val intro: String = "",
    val latestChapter: String = "",
    val chapterIndex: Int = 0,
    val page: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val lastReadAt: Long = 0,
    val groupId: Long = 0,            // 0 = ungrouped
    /** Global char position for lazily indexed local books; excluded from backup JSON. */
    @kotlinx.serialization.Transient
    val progressPos: Int = -1
)

@Serializable
@Entity(tableName = "book_groups")
data class BookGroupEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sortOrder: Int = 0
)

@Serializable
@Entity(tableName = "sources")
data class SourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val url: String,
    val group: String = "",
    val enabled: Boolean = true,
    val json: String
)

/** 订阅源（Legado RssSource） */
@Serializable
@Entity(tableName = "rss_sources")
data class RssSourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val url: String,
    val group: String = "",
    val enabled: Boolean = true,
    val json: String
)

/** v0.4.67（T-26 cacheFirst）：订阅源列表页本地快照。
 *  按 (sourceId, groupIndex, page) 唯一；payload 为 RssPage 的 JSON。 */
@Entity(
    tableName = "rss_page_cache",
    primaryKeys = ["sourceId", "groupIndex", "page"],
    indices = [androidx.room.Index("sourceId"), androidx.room.Index("savedAt")]
)
data class RssPageCacheEntity(
    val sourceId: Long,
    val groupIndex: Int,
    val page: Int,
    val requestUrl: String = "",
    val payload: String,
    val savedAt: Long
)

@Serializable
@Entity(tableName = "book_source_refs", indices = [androidx.room.Index("bookId")])
data class BookSourceRefEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val sourceId: Long,
    val bookUrl: String,
    val lastChapterIndex: Int = 0,
    val lastChapterTitle: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
@Entity(tableName = "replace_rules")
data class ReplaceRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String = "",
    val group: String = "",
    val pattern: String = "",
    val replacement: String = "",
    val scope: String = "",          // legado scope: sourceName||sourceUrl 过滤（空 = 全局）
    val isRegex: Boolean = false,
    val enabled: Boolean = true,
    val sortOrder: Int = 0
)

@Serializable
@Entity(tableName = "book_chapters", primaryKeys = ["bookId", "idx"], indices = [androidx.room.Index("bookId")])
data class BookChapterEntity(
    val bookId: Long,
    val idx: Int,
    val title: String,
    /** [startPos, endPos) char offsets into the whole decoded text; -1 = standalone chapter file. */
    val startPos: Int = -1,
    val endPos: Int = -1
)

@Dao
interface BookChapterDao {
    @Query("SELECT * FROM book_chapters WHERE bookId = :bookId ORDER BY idx")
    suspend fun byBook(bookId: Long): List<BookChapterEntity>

    @Query("SELECT COUNT(*) FROM book_chapters WHERE bookId = :bookId")
    suspend fun countByBook(bookId: Long): Int

    @Insert
    suspend fun insertAll(rows: List<BookChapterEntity>)

    @Query("DELETE FROM book_chapters WHERE bookId = :bookId")
    suspend fun deleteByBook(bookId: Long)

    @Query("DELETE FROM book_chapters")
    suspend fun deleteAll()
}

@Dao
interface BookSourceRefDao {
    @Query("SELECT * FROM book_source_refs WHERE bookId = :bookId")
    suspend fun byBook(bookId: Long): List<BookSourceRefEntity>

    @Query("SELECT * FROM book_source_refs WHERE bookId = :bookId AND sourceId = :sourceId LIMIT 1")
    suspend fun byBookAndSource(bookId: Long, sourceId: Long): BookSourceRefEntity?

    @Insert
    suspend fun insert(ref: BookSourceRefEntity): Long

    @Update
    suspend fun update(ref: BookSourceRefEntity)

    @Query("DELETE FROM book_source_refs WHERE bookId = :bookId")
    suspend fun deleteByBook(bookId: Long)

    @Query("SELECT * FROM book_source_refs")
    suspend fun all(): List<BookSourceRefEntity>

    @Query("DELETE FROM book_source_refs")
    suspend fun deleteAll()

    @Query("DELETE FROM book_source_refs WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ReplaceRuleDao {
    @Query("SELECT * FROM replace_rules ORDER BY sortOrder, id")
    fun all(): Flow<List<ReplaceRuleEntity>>

    @Query("SELECT * FROM replace_rules WHERE enabled = 1 ORDER BY sortOrder, id")
    suspend fun enabledOrdered(): List<ReplaceRuleEntity>

    @Query("SELECT * FROM replace_rules ORDER BY sortOrder, id")
    suspend fun allOrdered(): List<ReplaceRuleEntity>

    @Query("SELECT COUNT(*) FROM replace_rules")
    suspend fun count(): Int

    @Insert
    suspend fun insert(rule: ReplaceRuleEntity): Long

    @Update
    suspend fun update(rule: ReplaceRuleEntity)

    @Query("DELETE FROM replace_rules")
    suspend fun clear()

    @Query("DELETE FROM replace_rules WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface BookGroupDao {
    @Query("SELECT * FROM book_groups ORDER BY sortOrder, id")
    fun all(): Flow<List<BookGroupEntity>>

    @Query("SELECT * FROM book_groups ORDER BY sortOrder, id")
    suspend fun allOrdered(): List<BookGroupEntity>

    @Query("SELECT * FROM book_groups WHERE id = :id")
    suspend fun byId(id: Long): BookGroupEntity?

    @Query("SELECT * FROM book_groups WHERE name = :name LIMIT 1")
    suspend fun byName(name: String): BookGroupEntity?

    @Insert
    suspend fun insert(group: BookGroupEntity): Long

    @Update
    suspend fun update(group: BookGroupEntity)

    /** Delete group only; books fall back to ungrouped via clearGroupOf. */
    @Query("DELETE FROM book_groups WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE books SET groupId = 0 WHERE groupId = :groupId")
    suspend fun clearGroupOf(groupId: Long)

    @Query("SELECT COUNT(*) FROM books WHERE groupId = :groupId")
    suspend fun bookCount(groupId: Long): Int

    @Query("DELETE FROM book_groups")
    suspend fun clear()
}

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY lastReadAt DESC, id DESC")
    fun all(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun byId(id: Long): BookEntity?

    /** 书架去重：同源 + 同内容 URL 视为同一本书 */
    @Query("SELECT * FROM books WHERE sourceId = :sourceId AND uri = :uri LIMIT 1")
    suspend fun bySourceAndUri(sourceId: Long, uri: String): BookEntity?

    @Query("SELECT * FROM books")
    suspend fun allBooks(): List<BookEntity>

    @Query("DELETE FROM books")
    suspend fun clear()

    @Insert
    suspend fun insert(book: BookEntity): Long

    @Insert
    suspend fun insertAll(books: List<BookEntity>)

    @Update
    suspend fun update(book: BookEntity)

    /**
     * v0.4.65：只更新阅读进度四个字段。
     * 旧实现 saveProgress 用整行 @Update 覆盖——阅读器持有的 BookEntity 是进入时的快照，
     * 期间若在书架改名/换分组/改封面，保存进度会把旧值整体写回，覆盖用户的新改动。
     */
    @Query(
        "UPDATE books SET chapterIndex = :chapterIndex, page = :page, " +
            "lastReadAt = :lastReadAt, progressPos = :progressPos WHERE id = :id"
    )
    suspend fun updateProgress(
        id: Long,
        chapterIndex: Int,
        page: Int,
        lastReadAt: Long,
        progressPos: Int
    )

    @Query("DELETE FROM books WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE books SET groupId = :groupId WHERE id IN (:ids)")
    suspend fun setGroup(ids: List<Long>, groupId: Long)

    @Query("DELETE FROM books WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

@Dao
interface SourceDao {
    @Query("SELECT * FROM sources ORDER BY name")
    fun all(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM sources WHERE id = :id")
    suspend fun byId(id: Long): SourceEntity?

    @Query("SELECT * FROM sources WHERE enabled = 1")
    suspend fun enabled(): List<SourceEntity>

    @Query("SELECT * FROM sources")
    suspend fun allSources(): List<SourceEntity>

    @Query("DELETE FROM sources")
    suspend fun clear()

    @Insert
    suspend fun insert(source: SourceEntity): Long

    @Insert
    suspend fun insertAll(list: List<SourceEntity>)

    @Update
    suspend fun update(source: SourceEntity)

    @Query("UPDATE sources SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM sources WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT COUNT(*) FROM sources WHERE url = :url")
    suspend fun countByUrl(url: String): Int
}

@Dao
interface RssSourceDao {
    @Query("SELECT * FROM rss_sources ORDER BY name")
    fun all(): Flow<List<RssSourceEntity>>

    @Query("SELECT * FROM rss_sources WHERE id = :id")
    suspend fun byId(id: Long): RssSourceEntity?

    @Query("SELECT * FROM rss_sources")
    suspend fun allSources(): List<RssSourceEntity>

    @Insert
    suspend fun insert(source: RssSourceEntity): Long

    @Query("UPDATE rss_sources SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM rss_sources WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT COUNT(*) FROM rss_sources WHERE url = :url")
    suspend fun countByUrl(url: String): Int
}

/** v0.4.67：订阅源列表页快照 DAO（cacheFirst 用）。 */
@Dao
interface RssPageCacheDao {
    @Query(
        "SELECT * FROM rss_page_cache WHERE sourceId = :sourceId " +
            "AND groupIndex = :groupIndex AND page = :page LIMIT 1"
    )
    suspend fun get(sourceId: Long, groupIndex: Int, page: Int): RssPageCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: RssPageCacheEntity)

    @Query("DELETE FROM rss_page_cache WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: Long)

    @Query("DELETE FROM rss_page_cache WHERE savedAt < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    @Query("DELETE FROM rss_page_cache WHERE sourceId = :sourceId AND groupIndex = :groupIndex " +
        "AND page NOT IN (SELECT page FROM rss_page_cache WHERE sourceId = :sourceId " +
        "AND groupIndex = :groupIndex ORDER BY savedAt DESC LIMIT :keep)")
    suspend fun pruneGroup(sourceId: Long, groupIndex: Int, keep: Int)
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `rss_sources` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`url` TEXT NOT NULL, " +
                "`group` TEXT NOT NULL, " +
                "`enabled` INTEGER NOT NULL, " +
                "`json` TEXT NOT NULL)"
        )
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `book_source_refs` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`bookId` INTEGER NOT NULL, " +
                "`sourceId` INTEGER NOT NULL, " +
                "`bookUrl` TEXT NOT NULL, " +
                "`lastChapterIndex` INTEGER NOT NULL, " +
                "`lastChapterTitle` TEXT NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_book_source_refs_bookId` ON `book_source_refs` (`bookId`)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `replace_rules` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`group` TEXT NOT NULL, " +
                "`pattern` TEXT NOT NULL, " +
                "`replacement` TEXT NOT NULL, " +
                "`scope` TEXT NOT NULL, " +
                "`isRegex` INTEGER NOT NULL, " +
                "`enabled` INTEGER NOT NULL, " +
                "`sortOrder` INTEGER NOT NULL)"
        )
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `book_groups` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`sortOrder` INTEGER NOT NULL)"
        )
        db.execSQL("ALTER TABLE `books` ADD COLUMN `groupId` INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `book_chapters` (" +
                "`bookId` INTEGER NOT NULL, " +
                "`idx` INTEGER NOT NULL, " +
                "`title` TEXT NOT NULL, " +
                "`startPos` INTEGER NOT NULL, " +
                "`endPos` INTEGER NOT NULL, " +
                "PRIMARY KEY(`bookId`, `idx`))"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_book_chapters_bookId` ON `book_chapters` (`bookId`)"
        )
        db.execSQL("ALTER TABLE `books` ADD COLUMN `progressPos` INTEGER NOT NULL DEFAULT -1")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `rss_page_cache` (" +
                "`sourceId` INTEGER NOT NULL, " +
                "`groupIndex` INTEGER NOT NULL, " +
                "`page` INTEGER NOT NULL, " +
                "`requestUrl` TEXT NOT NULL, " +
                "`payload` TEXT NOT NULL, " +
                "`savedAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`sourceId`, `groupIndex`, `page`))"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_rss_page_cache_sourceId` ON `rss_page_cache` (`sourceId`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_rss_page_cache_savedAt` ON `rss_page_cache` (`savedAt`)"
        )
    }
}

@Database(
    entities = [BookEntity::class, SourceEntity::class, RssSourceEntity::class,
        BookSourceRefEntity::class, ReplaceRuleEntity::class, BookGroupEntity::class,
        BookChapterEntity::class, RssPageCacheEntity::class],
    version = 6
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun bookDao(): BookDao
    abstract fun sourceDao(): SourceDao
    abstract fun rssSourceDao(): RssSourceDao
    abstract fun rssPageCacheDao(): RssPageCacheDao
    abstract fun bookSourceRefDao(): BookSourceRefDao
    abstract fun replaceRuleDao(): ReplaceRuleDao
    abstract fun bookGroupDao(): BookGroupDao
    abstract fun bookChapterDao(): BookChapterDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "lanread.db"
                ).addMigrations(
                    MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6
                ).build().also { instance = it }
            }
    }
}
