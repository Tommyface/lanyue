package io.lanread.app

import io.lanread.app.shelf.GroupInfo
import io.lanread.app.shelf.ShelfItem
import io.lanread.app.shelf.ShelfViewMode
import io.lanread.app.shelf.UNGROUPED_ID
import io.lanread.app.shelf.buildShelfItems
import io.lanread.app.shelf.booksForGroupView
import io.lanread.app.shelf.moveTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupModelTest {

    private val groups = listOf(
        GroupInfo(1, "G1", 1),
        GroupInfo(2, "G2", 2)
    )

    private fun books(vararg pairs: Pair<Long, Long>) = pairs.toList()

    @Test
    fun `all view emits headers and books in group order`() {
        val items = buildShelfItems(
            books(10L to 1L, 11L to 1L, 20L to 2L, 30L to UNGROUPED_ID),
            groups, ShelfViewMode.ALL, emptySet()
        )
        assertEquals(
            listOf("g1", "b10", "b11", "g2", "b20", "b30"),
            items.map { when (it) {
                is ShelfItem.Header -> "g${it.node.group.id}"
                is ShelfItem.Book -> "b${it.bookId}"
            } }
        )
    }

    @Test
    fun `collapsed group hides its books but keeps header`() {
        val items = buildShelfItems(
            books(10L to 1L, 30L to UNGROUPED_ID),
            groups, ShelfViewMode.ALL, setOf(1L)
        )
        assertTrue(items[0] is ShelfItem.Header)
        assertEquals(1, (items[0] as ShelfItem.Header).node.bookCount)
        // collapsed: next item skips straight to the ungrouped book
        assertEquals(30L, (items[1] as ShelfItem.Book).bookId)
    }

    @Test
    fun `empty groups are not shown in all view`() {
        val items = buildShelfItems(books(30L to UNGROUPED_ID), groups, ShelfViewMode.ALL, emptySet())
        assertTrue(items.none { it is ShelfItem.Header })
    }

    @Test
    fun `ungrouped view filters by zero and orphan group ids`() {
        // groupId 99 references a deleted group -> falls back to ungrouped
        val ids = booksForGroupView(
            books(30L to UNGROUPED_ID, 40L to 99L, 10L to 1L),
            groups, UNGROUPED_ID
        )
        assertEquals(listOf(30L, 40L), ids)
    }

    @Test
    fun `group view returns only that group`() {
        val ids = booksForGroupView(books(10L to 1L, 20L to 2L), groups, 2L)
        assertEquals(listOf(20L), ids)
    }

    @Test
    fun `move targets include ungrouped first and exclude source group`() {
        val targets = moveTargets(groups, excludeGroupId = 1L)
        assertEquals(UNGROUPED_ID, targets.first().id)
        assertEquals(listOf(2L), targets.drop(1).map { it.id })
    }

    @Test
    fun `ungrouped id constant is zero`() {
        assertEquals(0L, UNGROUPED_ID)
    }
}
