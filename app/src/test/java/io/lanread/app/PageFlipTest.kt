package io.lanread.app

import io.lanread.app.reader.FlipDecision
import io.lanread.app.reader.FlipDirection
import io.lanread.app.reader.FlipStateMachine
import io.lanread.app.reader.PageModes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageFlipTest {

    @Test
    fun `mode registry`() {
        assertEquals(4, PageModes.valid.size)
        assertTrue(PageModes.isHorizontal(PageModes.COVER))
        assertTrue(PageModes.isHorizontal(PageModes.SIMULATION))
        assertTrue(PageModes.isHorizontal(PageModes.NONE))
        assertFalse(PageModes.isHorizontal(PageModes.SCROLL))
        assertTrue(PageModes.hasCurlShading(PageModes.SIMULATION))
        assertFalse(PageModes.hasCurlShading(PageModes.COVER))
        assertFalse(PageModes.hasFlipAnimation(PageModes.NONE))
    }

    @Test
    fun `sanitize maps unknown to cover`() {
        assertEquals(PageModes.COVER, PageModes.sanitize(99))
        assertEquals(PageModes.NONE, PageModes.sanitize(PageModes.NONE))
        assertEquals(PageModes.COVER, PageModes.sanitize(-1))
    }

    @Test
    fun `forward drag accumulates progress and commits past threshold`() {
        val fsm = FlipStateMachine(commitThreshold = 0.35f)
        fsm.start(FlipDirection.FORWARD)
        // finger moves left (delta negative) => progress grows
        assertEquals(0.5f, fsm.onDrag(-500f, 1000), 0.0001f)
        assertEquals(FlipDecision.COMMIT, fsm.onDragEnd(0f))
    }

    @Test
    fun `small drag cancels`() {
        val fsm = FlipStateMachine(commitThreshold = 0.35f)
        fsm.start(FlipDirection.FORWARD)
        fsm.onDrag(-100f, 1000)
        assertEquals(FlipDecision.CANCEL, fsm.onDragEnd(0f))
    }

    @Test
    fun `fling commits below threshold`() {
        val fsm = FlipStateMachine()
        fsm.start(FlipDirection.FORWARD)
        fsm.onDrag(-50f, 1000)
        assertEquals(FlipDecision.COMMIT, fsm.onDragEnd(-2000f))
    }

    @Test
    fun `backward fling commits only for BACK direction`() {
        val fsm = FlipStateMachine()
        fsm.start(FlipDirection.BACK)
        fsm.onDrag(50f, 1000)   // finger right for BACK
        assertEquals(FlipDecision.COMMIT, fsm.onDragEnd(2000f))
    }

    @Test
    fun `drag clamped at zero and one`() {
        val fsm = FlipStateMachine()
        fsm.start(FlipDirection.FORWARD)
        assertEquals(0f, fsm.onDrag(500f, 1000), 0.0001f)   // wrong direction => 0
        assertEquals(1f, fsm.onDrag(-5000f, 1000), 0.0001f)
    }

    @Test
    fun `zero width view is safe`() {
        val fsm = FlipStateMachine()
        fsm.start(FlipDirection.FORWARD)
        assertEquals(0f, fsm.onDrag(-500f, 0), 0.0001f)
    }
}
