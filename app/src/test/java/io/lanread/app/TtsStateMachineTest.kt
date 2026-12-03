package io.lanread.app

import io.lanread.app.tts.TtsAction
import io.lanread.app.tts.TtsMode
import io.lanread.app.tts.TtsPhase
import io.lanread.app.tts.TtsStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsStateMachineTest {

    @Test
    fun `start plays the requested page`() {
        val m = TtsStateMachine()
        val a = m.start(2, 10, TtsMode.TO_CHAPTER_END)
        assertEquals(TtsPhase.PLAYING, m.phase)
        assertEquals(TtsAction.Speak(2), a)
    }

    @Test
    fun `single page mode finishes after page done`() {
        val m = TtsStateMachine()
        m.start(0, 5, TtsMode.SINGLE_PAGE)
        assertEquals(TtsAction.None, m.onPageDone(0))
        assertEquals(TtsPhase.IDLE, m.phase)
    }

    @Test
    fun `to chapter end flips through pages then stops`() {
        val m = TtsStateMachine()
        m.start(0, 3, TtsMode.TO_CHAPTER_END)
        assertEquals(TtsAction.FlipNext(1), m.onPageDone(0))
        m.onFlipCommitted(1)
        assertEquals(TtsAction.FlipNext(2), m.onPageDone(1))
        m.onFlipCommitted(2)
        assertEquals(TtsAction.None, m.onPageDone(2))
        assertEquals(TtsPhase.IDLE, m.phase)
    }

    @Test
    fun `continuous mode signals chapter end and resumes from page zero`() {
        val m = TtsStateMachine()
        m.start(0, 2, TtsMode.CONTINUOUS)
        m.onFlipCommitted(1)
        val a = m.onPageDone(1)
        assertEquals(TtsAction.ChapterEnd, a)
        assertTrue(m.awaitingChapter)
        // reader reloads next chapter content (3 pages)
        val b = m.onChapterLoaded(3)
        assertEquals(TtsAction.Speak(0), b)
        assertFalse(m.awaitingChapter)
        assertEquals(TtsPhase.PLAYING, m.phase)
    }

    @Test
    fun `pause and resume cycle`() {
        val m = TtsStateMachine()
        m.start(1, 5, TtsMode.TO_CHAPTER_END)
        m.pause()
        assertEquals(TtsPhase.PAUSED, m.phase)
        // page done while paused is ignored
        assertEquals(TtsAction.None, m.onPageDone(1))
        assertEquals(TtsAction.Speak(1), m.resume())
        assertEquals(TtsPhase.PLAYING, m.phase)
    }

    @Test
    fun `stop clears state and ignores late page done`() {
        val m = TtsStateMachine()
        m.start(0, 5, TtsMode.CONTINUOUS)
        m.stop()
        assertEquals(TtsPhase.IDLE, m.phase)
        assertEquals(TtsAction.None, m.onPageDone(0))
        assertFalse(m.isActive)
    }

    @Test
    fun `stale page done events are ignored`() {
        val m = TtsStateMachine()
        m.start(0, 5, TtsMode.TO_CHAPTER_END)
        m.onFlipCommitted(1)
        // old page 0 done after the flip landed: must not advance
        assertEquals(TtsAction.None, m.onPageDone(0))
        assertEquals(TtsPhase.PLAYING, m.phase)
    }

    @Test
    fun `flip committed while paused does not speak`() {
        val m = TtsStateMachine()
        m.start(0, 5, TtsMode.TO_CHAPTER_END)
        m.pause()
        assertEquals(TtsAction.None, m.onFlipCommitted(2))
        assertEquals(2, m.page)
    }

    @Test
    fun `chapter loaded without pending await is a no-op`() {
        val m = TtsStateMachine()
        assertEquals(TtsAction.None, m.onChapterLoaded(3))
        assertEquals(TtsPhase.IDLE, m.phase)
    }
}
