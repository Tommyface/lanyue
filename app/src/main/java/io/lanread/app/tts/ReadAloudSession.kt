package io.lanread.app.tts

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.lanread.app.data.Prefs
import java.util.Locale

/**
 * App-wide read-aloud session backed by the system TTS engine. Lives outside the
 * Activity so playback survives backgrounding; the foreground service only hosts
 * the notification controls and forwards actions here.
 *
 * Pure decision logic lives in [TtsStateMachine]; this object executes the actions
 * through reader-provided callbacks ([textAt], [onFlipTo], [onChapterEnd]).
 */
object ReadAloudSession {

    private val handler = Handler(Looper.getMainLooper())
    private val fsm = TtsStateMachine()

    // Observable mirrors for the Compose UI.
    var phase by mutableStateOf(TtsPhase.IDLE)
        private set
    var page by mutableStateOf(0)
        private set
    var totalPages by mutableStateOf(0)
        private set
    var engineReady by mutableStateOf(false)
        private set
    var rate by mutableStateOf(1.0f)
        private set
    var pitch by mutableStateOf(1.0f)
        private set
    var error by mutableStateOf<String?>(null)

    // Reader-provided hooks.
    private var textAt: (Int) -> String = { "" }
    private var onFlipTo: (Int) -> Unit = {}
    private var onChapterEnd: () -> Unit = {}

    private var engine: TextToSpeech? = null
    private var pendingEnginePkg: String? = null
    private var utteranceSeq = 0
    private var pendingStartPage = -1
    private var pendingStartTotal = 0
    private var pendingStartMode: TtsMode? = null

    val isActive: Boolean get() = fsm.isActive
    val awaitingChapter: Boolean get() = fsm.awaitingChapter

    /** Start (or restart) read-aloud at [startPage] with the given mode. */
    fun start(
        context: Context,
        startPage: Int,
        total: Int,
        mode: TtsMode,
        textAt: (Int) -> String,
        onFlipTo: (Int) -> Unit,
        onChapterEnd: () -> Unit
    ) {
        this.textAt = textAt
        this.onFlipTo = onFlipTo
        this.onChapterEnd = onChapterEnd
        error = null
        rate = Prefs.ttsRate(context)
        pitch = Prefs.ttsPitch(context)
        ensureEngine(context)
        val action = fsm.start(startPage, total, mode)
        sync()
        ReadAloudService.startForeground(context)
        if (engineReady) execute(action) else pendingStart(action)
    }

    /** Re-bind callbacks when the reader screen is recreated (process kept alive). */
    fun rebind(
        textAt: (Int) -> String,
        onFlipTo: (Int) -> Unit,
        onChapterEnd: () -> Unit
    ) {
        this.textAt = textAt
        this.onFlipTo = onFlipTo
        this.onChapterEnd = onChapterEnd
    }

    fun pause() {
        engine?.stop()
        fsm.pause()
        sync()
        notifyState()
    }

    fun resume() {
        val action = fsm.resume()
        sync()
        execute(action)
        notifyState()
    }

    fun toggle() {
        if (phase == TtsPhase.PLAYING) pause() else resume()
    }

    fun stop(context: Context?) {
        engine?.stop()
        fsm.stop()
        pendingStartMode = null
        pendingStartPage = -1
        sync()
        if (context != null) ReadAloudService.stopAll(context)
        notifyState()
    }

    /** Flip landed on [newPage] (manual gesture or auto FlipNext) while playing. */
    fun onPageShown(newPage: Int) {
        fsm.onPageShown(newPage)
        page = newPage
        val action = fsm.onFlipCommitted(newPage)
        execute(action)
    }

    /** Reader reports current page count changed (re-layout, font size, chapter). */
    fun onPageCountChanged(total: Int) {
        fsm.setTotalPages(total)
        totalPages = total
    }

    /** CONTINUOUS: next chapter content is ready; resume from its first page. */
    fun onChapterContentLoaded(newTotal: Int) {
        val action = fsm.onChapterLoaded(newTotal)
        sync()
        execute(action)
    }

    fun next(context: Context) {
        val target = fsm.page + 1
        if (target < fsm.totalPages) onFlipTo(target)
    }

    fun prev() {
        val target = fsm.page - 1
        if (target >= 0) onFlipTo(target)
    }

    fun setRate(context: Context, v: Float) {
        rate = v
        Prefs.setTtsRate(context, v)
        engine?.setSpeechRate(v)
    }

    fun setPitch(context: Context, v: Float) {
        pitch = v
        Prefs.setTtsPitch(context, v)
        engine?.setPitch(v)
    }

    /** Switch engine package; re-creates the TextToSpeech instance. */
    fun switchEngine(context: Context, pkg: String?) {
        Prefs.setTtsEngine(context, pkg ?: "")
        engine?.let { it.stop(); it.shutdown() }
        engine = null
        engineReady = false
        ensureEngine(context)
    }

    // ---------- internals ----------

    private fun ensureEngine(context: Context) {
        if (engine != null) return
        val appCtx = context.applicationContext
        pendingEnginePkg = Prefs.ttsEngine(appCtx).ifBlank { null }
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                val e = engine ?: return@OnInitListener
                pickChinese(e)
                e.setSpeechRate(rate)
                e.setPitch(pitch)
                engineReady = true
                // pending start may have queued while the engine was initializing
                pendingStartMode?.let { mode ->
                    pendingStartMode = null
                    execute(fsm.start(pendingStartPage, pendingStartTotal, mode))
                }
            } else {
                engineReady = false
                error = "TTS_ENGINE_FAILED"
                fsm.stop()
                sync()
            }
        }
        engine = if (pendingEnginePkg != null) {
            TextToSpeech(appCtx, listener, pendingEnginePkg)
        } else {
            TextToSpeech(appCtx, listener)
        }
        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onError(id: String?, errorCode: Int) = unit { handleDone(id) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = unit { handleDone(id) }
            override fun onDone(id: String?) = unit { handleDone(id) }
        })
    }

    /** Prefer a Chinese voice: zh_CN first, then any zh variant, then system default. */
    private fun pickChinese(e: TextToSpeech) {
        val langs = runCatching { e.availableLanguages }.getOrNull() ?: emptySet()
        val pick = langs.firstOrNull { it.language == "zh" && it.country == "CN" }
            ?: langs.firstOrNull { it.language == "zh" }
            ?: Locale.SIMPLIFIED_CHINESE
        runCatching { e.language = pick }
    }

    private fun pendingStart(action: TtsAction) {
        if (action is TtsAction.Speak) {
            pendingStartPage = action.page
            pendingStartMode = fsm.mode
            pendingStartTotal = fsm.totalPages
        }
    }

    private fun execute(action: TtsAction) {
        when (action) {
            is TtsAction.Speak -> speakPage(action.page)
            is TtsAction.FlipNext -> onFlipTo(action.page)
            TtsAction.ChapterEnd -> onChapterEnd()
            TtsAction.None -> {}
        }
    }

    private fun speakPage(p: Int) {
        val e = engine
        if (e == null || !engineReady) {
            pendingStartPage = p
            pendingStartMode = fsm.mode
            pendingStartTotal = fsm.totalPages
            return
        }
        e.stop()
        val text = textAt(p)
        val chunks = TtsSegmenter.split(text)
        if (chunks.isEmpty()) {
            handler.post { finishBatch(p) }
            return
        }
        utteranceSeq++
        val prefix = "tts-$utteranceSeq-"
        val lastId = "$prefix${chunks.size - 1}"
        chunks.forEachIndexed { i, c ->
            e.speak(c, TextToSpeech.QUEUE_ADD, null, "$prefix$i")
        }
        // track which batch is the latest so stale onDone from old batches are ignored
        lastQueuedId = lastId
        lastQueuedPage = p
    }

    private var lastQueuedId: String? = null
    private var lastQueuedPage: Int = -1

    private fun handleDone(id: String?) {
        val lastId = lastQueuedId ?: return
        if (id != lastId) return
        val p = lastQueuedPage
        lastQueuedId = null
        handler.post { finishBatch(p) }
    }

    private fun finishBatch(p: Int) {
        if (!fsm.isActive) return
        val action = fsm.onPageDone(p)
        sync()
        notifyState()
        execute(action)
    }

    private fun sync() {
        phase = fsm.phase
        page = fsm.page
        totalPages = fsm.totalPages
    }

    private fun notifyState() {
        // The service (if running) refreshes its notification on phase changes.
        ReadAloudService.onSessionChanged()
    }

    private inline fun unit(block: () -> Unit): Unit { block(); return Unit }
}
