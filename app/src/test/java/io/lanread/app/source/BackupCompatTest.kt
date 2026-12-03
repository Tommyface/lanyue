package io.lanread.app.source

import io.lanread.app.data.BookEntity
import io.lanread.app.data.BookSourceRefEntity
import io.lanread.app.data.ReplaceRuleEntity
import io.lanread.app.data.SourceEntity
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCompatTest {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /** Schema-1 backup (no replace rules / source refs): must import with empty new sections. */
    @Test
    fun `old backup without new fields decodes with defaults`() {
        val legacy = """
            {
              "app": "LanRead",
              "schema": 1,
              "exportedAt": 1700000000000,
              "books": [
                {"id": 1, "title": "Old Book", "type": 0, "uri": "content://x"}
              ],
              "sources": [
                {"id": 7, "name": "Src", "url": "https://s.example", "json": "{}"}
              ]
            }
        """.trimIndent()
        val data = json.decodeFromString(BackupData.serializer(), legacy)
        assertEquals("Old Book", data.books.single().title)
        assertTrue(data.replaceRules.isEmpty())
        assertTrue(data.bookSourceRefs.isEmpty())
    }

    @Test
    fun `schema 2 round trip keeps rules and refs`() {
        val data = BackupData(
            exportedAt = 1700000000000L,
            books = listOf(BookEntity(id = 1, title = "B"), BookEntity(id = 2, title = "B2")),
            sources = listOf(SourceEntity(id = 7, name = "S", url = "u", json = "{}")),
            replaceRules = listOf(
                ReplaceRuleEntity(id = 3, name = "r", pattern = "a", replacement = "b", isRegex = false, sortOrder = 1)
            ),
            bookSourceRefs = listOf(
                BookSourceRefEntity(id = 9, bookId = 1, sourceId = 7, bookUrl = "u1", lastChapterIndex = 4, lastChapterTitle = "t")
            )
        )
        val text = json.encodeToString(BackupData.serializer(), data)
        assertTrue(text.contains("\"replaceRules\""))
        assertTrue(text.contains("\"bookSourceRefs\""))
        val back = json.decodeFromString(BackupData.serializer(), text)
        assertEquals(1, back.replaceRules.size)
        assertEquals("a", back.replaceRules[0].pattern)
        assertEquals(1, back.bookSourceRefs.size)
        assertEquals(7L, back.bookSourceRefs[0].sourceId)
        assertEquals("t", back.bookSourceRefs[0].lastChapterTitle)
    }

}
