package io.lanread.app.reader

/**
 * Page-mode registry and flip state machine (pure logic, unit-testable).
 *
 * Modes:
 *  0 = cover (horizontal slide, both pages move together)
 *  1 = vertical scroll (no pagination)
 *  2 = simulation (horizontal slide + simulated page-curl shading)
 *  3 = none (instant page change)
 */
object PageModes {
    const val COVER = 0
    const val SCROLL = 1
    const val SIMULATION = 2
    const val NONE = 3

    val valid = intArrayOf(COVER, SCROLL, SIMULATION, NONE)

    fun isValid(v: Int): Boolean = v in valid

    fun sanitize(v: Int): Int = if (isValid(v)) v else COVER

    fun isHorizontal(v: Int): Boolean = v != SCROLL

    fun hasFlipAnimation(v: Int): Boolean = v == COVER || v == SIMULATION

    fun hasCurlShading(v: Int): Boolean = v == SIMULATION
}

enum class FlipDirection { FORWARD, BACK }

enum class FlipDecision { COMMIT, CANCEL }

/**
 * Drag-to-flip state machine. Direction is fixed when the flip starts
 * (FORWARD: finger moves left / content slides toward the next page;
 *  BACK: finger moves right). Progress is 0..1 of the flip distance.
 */
class FlipStateMachine(
    private val commitThreshold: Float = 0.35f,
    private val flingVelocity: Float = 1200f
) {
    var progress: Float = 0f
        private set

    var direction: FlipDirection = FlipDirection.FORWARD
        private set

    fun start(dir: FlipDirection) {
        direction = dir
        progress = 0f
    }

    /** Accumulate a raw horizontal drag delta (px). Rightward finger movement is positive. */
    fun onDrag(deltaPx: Float, viewWidthPx: Int): Float {
        if (viewWidthPx <= 0) return progress
        val effective = when (direction) {
            FlipDirection.FORWARD -> -deltaPx
            FlipDirection.BACK -> deltaPx
        }
        progress = (progress + effective / viewWidthPx).coerceIn(0f, 1f)
        return progress
    }

    /** Decide at drag end based on accumulated progress and fling velocity (px/s; leftward negative). */
    fun onDragEnd(velocityPxPerSec: Float): FlipDecision {
        val decided: FlipDecision = when {
            velocityPxPerSec <= -flingVelocity && direction == FlipDirection.FORWARD -> FlipDecision.COMMIT
            velocityPxPerSec >= flingVelocity && direction == FlipDirection.BACK -> FlipDecision.COMMIT
            progress >= commitThreshold -> FlipDecision.COMMIT
            else -> FlipDecision.CANCEL
        }
        progress = 0f
        return decided
    }
}
