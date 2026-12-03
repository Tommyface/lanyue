package io.lanread.app.tts

/**
 * Pure-JVM playback state machine for read-aloud. Tracks phase, current page and mode,
 * and decides the next action after each event. UI layer executes the actions
 * (speak page text, flip page, finish session) so it stays testable without Android.
 */
enum class TtsPhase { IDLE, PLAYING, PAUSED }

/** Read mode: single page only, read to chapter end, or continuous with auto page flips. */
enum class TtsMode { SINGLE_PAGE, TO_CHAPTER_END, CONTINUOUS }

sealed class TtsAction {
    /** Speak the text of the given page. */
    data class Speak(val page: Int) : TtsAction()

    /** Flip to the next page (auto-advance); speaking happens after the flip lands. */
    data class FlipNext(val page: Int) : TtsAction()

    /** Chapter is over; caller decides to load next chapter (CONTINUOUS) or finish. */
    object ChapterEnd : TtsAction()

    /** Nothing to do. */
    object None : TtsAction()
}

class TtsStateMachine(initialTotal: Int = 0) {

    var phase: TtsPhase = TtsPhase.IDLE
        private set
    var page: Int = 0
        private set
    var totalPages: Int = initialTotal
        private set
    var mode: TtsMode = TtsMode.SINGLE_PAGE
        private set

    /** Waiting for the reader to reload chapter content (CONTINUOUS crossing a chapter). */
    var awaitingChapter: Boolean = false
        private set

    val isActive: Boolean get() = phase != TtsPhase.IDLE

    fun setTotalPages(n: Int) {
        totalPages = n
    }

    /** Manual or auto flip landed on [new]; keep progress in sync. */
    fun onPageShown(new: Int) {
        page = new
    }

    fun start(page: Int, total: Int, mode: TtsMode): TtsAction {
        this.page = page.coerceAtLeast(0)
        this.totalPages = total
        this.mode = mode
        this.awaitingChapter = false
        phase = TtsPhase.PLAYING
        return TtsAction.Speak(this.page)
    }

    fun pause(): TtsAction {
        if (phase == TtsPhase.PLAYING) phase = TtsPhase.PAUSED
        return TtsAction.None
    }

    fun resume(): TtsAction {
        if (phase == TtsPhase.PAUSED) {
            phase = TtsPhase.PLAYING
            return TtsAction.Speak(page)
        }
        return TtsAction.None
    }

    fun stop() {
        phase = TtsPhase.IDLE
        awaitingChapter = false
    }

    /** Current utterance batch finished for [page]. */
    fun onPageDone(donePage: Int): TtsAction {
        if (phase != TtsPhase.PLAYING || donePage != page) return TtsAction.None
        return when (mode) {
            TtsMode.SINGLE_PAGE -> {
                phase = TtsPhase.IDLE
                TtsAction.None
            }
            TtsMode.TO_CHAPTER_END ->
                if (page < totalPages - 1) {
                    val next = page + 1
                    TtsAction.FlipNext(next)
                } else {
                    phase = TtsPhase.IDLE
                    TtsAction.None
                }
            TtsMode.CONTINUOUS ->
                if (page < totalPages - 1) {
                    val next = page + 1
                    TtsAction.FlipNext(next)
                } else {
                    awaitingChapter = true
                    TtsAction.ChapterEnd
                }
        }
    }

    /** Next page landed after FlipNext (or manual flip) while playing: speak it. */
    fun onFlipCommitted(newPage: Int): TtsAction {
        page = newPage
        if (phase != TtsPhase.PLAYING) return TtsAction.None
        return TtsAction.Speak(newPage)
    }

    /** CONTINUOUS: new chapter content is ready; restart from its first page. */
    fun onChapterLoaded(newTotal: Int): TtsAction {
        if (!awaitingChapter) return TtsAction.None
        awaitingChapter = false
        totalPages = newTotal
        page = 0
        phase = if (phase == TtsPhase.IDLE) TtsPhase.IDLE else TtsPhase.PLAYING
        if (phase == TtsPhase.PLAYING) return TtsAction.Speak(0)
        return TtsAction.None
    }
}
