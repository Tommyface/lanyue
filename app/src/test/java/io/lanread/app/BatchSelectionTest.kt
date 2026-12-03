package io.lanread.app

import io.lanread.app.shelf.BatchSelection
import io.lanread.app.shelf.BatchAction
import io.lanread.app.shelf.applyBatchOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchSelectionTest {

    @Test
    fun `toggle adds and removes`() {
        var s = BatchSelection()
        s = s.toggle(1)
        assertEquals(1, s.count)
        s = s.toggle(1)
        assertTrue(s.isEmpty)
    }

    @Test
    fun `selectAll unions and invert complements within scope`() {
        var s = BatchSelection().toggle(1)
        s = s.selectAll(listOf(2, 3))
        assertEquals(setOf(1L, 2L, 3L), s.selected)
        s = s.invert(listOf(1, 2, 3, 4))
        assertEquals(setOf(4L), s.selected)
    }

    @Test
    fun `delete requires second confirmation step`() {
        val s = BatchSelection().toggle(1)
        val (pending, action) = applyBatchOp(s, BatchSelection.Op.Delete(s.selected))
        assertTrue(pending.deleteConfirmPending)
        assertEquals(BatchAction.Cancelled, action)
        val (done, action2) = applyBatchOp(pending, BatchSelection.Op.Delete(pending.selected))
        assertEquals(BatchAction.ConfirmDelete(setOf(1L)), action2)
        assertTrue(done.isEmpty)
    }

    @Test
    fun `move and cache execute immediately and clear selection`() {
        val s = BatchSelection().toggle(7)
        val (s1, a1) = applyBatchOp(s, BatchSelection.Op.Move(s.selected, 3L))
        assertEquals(BatchAction.Move(setOf(7L), 3L), a1)
        assertTrue(s1.isEmpty)
        val (s2, a2) = applyBatchOp(s, BatchSelection.Op.Cache(s.selected))
        assertEquals(BatchAction.Cache(setOf(7L)), a2)
        assertTrue(s2.isEmpty)
    }

    @Test
    fun `delete on empty selection is a no-op gate`() {
        val s = BatchSelection()
        val (next, action) = applyBatchOp(s, BatchSelection.Op.Delete(emptySet()))
        assertTrue(next.isEmpty && !next.deleteConfirmPending)
        assertEquals(BatchAction.Cancelled, action)
    }

    @Test
    fun `toggle resets pending delete confirmation`() {
        var s = BatchSelection().toggle(1)
        s = s.requestDeleteConfirm()
        assertTrue(s.deleteConfirmPending)
        s = s.toggle(2)
        assertTrue(!s.deleteConfirmPending)
    }
}
