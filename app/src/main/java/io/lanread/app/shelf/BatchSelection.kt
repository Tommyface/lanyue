package io.lanread.app.shelf

/**
 * Pure-JVM multi-select state machine for shelf batch management.
 */

data class BatchSelection(
    val selected: Set<Long> = emptySet(),
    val deleteConfirmPending: Boolean = false
) {
    val count: Int get() = selected.size
    val isEmpty: Boolean get() = selected.isEmpty()

    fun toggle(id: Long): BatchSelection =
        copy(
            selected = if (id in selected) selected - id else selected + id,
            deleteConfirmPending = false
        )

    fun selectAll(allIds: List<Long>): BatchSelection =
        copy(selected = selected + allIds, deleteConfirmPending = false)

    fun invert(allIds: List<Long>): BatchSelection =
        copy(selected = allIds.toSet() - selected, deleteConfirmPending = false)

    fun clear(): BatchSelection = copy(selected = emptySet(), deleteConfirmPending = false)

    fun requestDeleteConfirm(): BatchSelection =
        if (isEmpty) this else copy(deleteConfirmPending = true)

    fun cancelDeleteConfirm(): BatchSelection = copy(deleteConfirmPending = false)

    sealed class Op {
        data class Move(val bookIds: Set<Long>, val targetGroupId: Long) : Op()
        data class Delete(val bookIds: Set<Long>) : Op()
        data class Cache(val bookIds: Set<Long>) : Op()
    }

    /** Gate: delete requires a confirmed second step. */
    fun resolve(op: Op): BatchSelection {
        val next = when (op) {
            is Op.Delete -> if (deleteConfirmPending) this else return this
            else -> this
        }
        return next.clear()
    }
}

sealed class BatchAction {
    data class ConfirmDelete(val ids: Set<Long>) : BatchAction()
    data class Move(val ids: Set<Long>, val groupId: Long) : BatchAction()
    data class Cache(val ids: Set<Long>) : BatchAction()
    object Cancelled : BatchAction()
}

/**
 * Turn a requested op into a BatchAction. Delete only fires after
 * requestDeleteConfirm() (second-step confirmation).
 */
fun applyBatchOp(state: BatchSelection, op: BatchSelection.Op): Pair<BatchSelection, BatchAction> {
    return when (op) {
        is BatchSelection.Op.Delete ->
            if (state.deleteConfirmPending) {
                state.resolve(op) to BatchAction.ConfirmDelete(op.bookIds)
            } else {
                state.requestDeleteConfirm() to BatchAction.Cancelled
            }
        is BatchSelection.Op.Move ->
            state.resolve(op) to BatchAction.Move(op.bookIds, op.targetGroupId)
        is BatchSelection.Op.Cache ->
            state.resolve(op) to BatchAction.Cache(op.bookIds)
    }
}
