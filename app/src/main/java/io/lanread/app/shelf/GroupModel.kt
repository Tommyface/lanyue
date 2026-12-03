package io.lanread.app.shelf

/**
 * Pure-JVM shelf grouping model: view modes, collapsible group tree and
 * display-item assembly. No Android dependencies.
 */

const val UNGROUPED_ID = 0L

enum class ShelfViewMode { ALL, UNGROUPED, GROUP }

data class GroupInfo(val id: Long, val name: String, val sortOrder: Int)

data class GroupNode(
    val group: GroupInfo,
    val bookCount: Int,
    val collapsed: Boolean
)

sealed class ShelfItem {
    data class Header(val node: GroupNode) : ShelfItem()
    data class Book(val bookId: Long) : ShelfItem()
}

data class GroupRef(val id: Long, val name: String)

/** Group move targets: existing groups plus "ungrouped" placeholder. */
fun moveTargets(groups: List<GroupInfo>, excludeGroupId: Long): List<GroupRef> =
    listOf(GroupRef(UNGROUPED_ID, "")) +
        groups.filter { it.id != excludeGroupId }.map { GroupRef(it.id, it.name) }

/** Books whose groupId does not match any live group are treated as ungrouped. */
fun booksInGroup(books: List<Pair<Long, Long>>, groupId: Long): List<Long> =
    books.filter { it.second == groupId }.map { it.first }

fun buildShelfItems(
    books: List<Pair<Long, Long>>,          // (bookId, groupId)
    groups: List<GroupInfo>,
    mode: ShelfViewMode,
    collapsed: Set<Long>
): List<ShelfItem> {
    val liveIds = groups.map { it.id }.toSet()
    // Books whose group was deleted fall back to ungrouped.
    val knownBooks = books.map { (id, g) ->
        if (g != UNGROUPED_ID && g !in liveIds) id to UNGROUPED_ID else id to g
    }
    return when (mode) {
        ShelfViewMode.UNGROUPED ->
            booksInGroup(knownBooks, UNGROUPED_ID).map { ShelfItem.Book(it) }
        ShelfViewMode.GROUP -> emptyList()     // caller filters by selected group id
        ShelfViewMode.ALL ->
            buildList {
                groups.forEach { g ->
                    val ids = booksInGroup(knownBooks, g.id)
                    if (ids.isEmpty()) return@forEach
                    add(
                        ShelfItem.Header(
                            GroupNode(g, ids.size, collapsed.contains(g.id))
                        )
                    )
                    if (!collapsed.contains(g.id)) ids.forEach { add(ShelfItem.Book(it)) }
                }
                booksInGroup(knownBooks, UNGROUPED_ID).forEach { add(ShelfItem.Book(it)) }
            }
    }
}

/** Books shown in a single-group view (mode == GROUP with the group id). */
fun booksForGroupView(
    books: List<Pair<Long, Long>>,
    groups: List<GroupInfo>,
    groupId: Long
): List<Long> {
    val liveIds = groups.map { it.id }.toSet()
    val known = books.map { (id, g) ->
        if (g != UNGROUPED_ID && g !in liveIds) id to UNGROUPED_ID else id to g
    }
    return booksInGroup(known, groupId)
}
