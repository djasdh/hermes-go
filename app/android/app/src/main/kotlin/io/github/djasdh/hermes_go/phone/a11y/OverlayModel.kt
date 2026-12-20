package io.github.djasdh.hermes_go.phone.a11y

import kotlin.math.roundToInt

internal data class StatusLine(
    val text: String,
    /** The 免确认 prefix was there: nothing in this task asks. */
    val waived: Boolean,
    /** An action (tap, type, scroll, key) rather than reading the screen: it goes into the steps. */
    val acting: Boolean,
)

/**
 * Takes the prefixes off the core's lines. [waivedFormat] and [actingFormat] are the core's own
 * formats in the app language (`phone_waived_status`, `phone_acting`), so the prefixes match
 * whichever language the line came in.
 */
internal class StatusLines(waivedFormat: String, actingFormat: String) {
    private val waived = prefixOf(waivedFormat)
    private val acting = prefixOf(actingFormat)

    fun parse(raw: String): StatusLine {
        val whole = raw.trim()
        var t = whole
        var isWaived = false
        if (waived != null && t.startsWith(waived)) {
            isWaived = true
            t = t.substring(waived.length).trim()
        }
        var isActing = false
        if (acting != null && t.startsWith(acting)) {
            isActing = true
            t = t.substring(acting.length).trim()
        }
        return StatusLine(t.ifEmpty { whole }, isWaived, isActing)
    }

    companion object {
        /** What a one-argument format says before the argument (「免确认 · %1$s」 → 「免确认 · 」); null unless it ends in it. */
        fun prefixOf(format: String): String? {
            for (arg in ARGS) if (format.endsWith(arg)) return format.dropLast(arg.length).takeIf { it.isNotBlank() }
            return null
        }

        private val ARGS = listOf("%1\$s", "%s")
    }
}

internal class StepHistory {
    private var previous: String? = null
    var count = 0
        private set

    fun add(line: StatusLine) {
        if (!line.acting || previous == line.text) return
        count++
        previous = line.text
    }
    fun clear() {
        previous = null
        count = 0
    }
}

/**
 * The ball's press-and-hold stop: a tap restores the preview; holding still for [armMs] starts a ring
 * filling round the ball, and at [armMs] + [fillMs] the task stops. Letting go while it fills
 * cancels (it is neither a tap nor a stop); moving past the touch slop is a drag, never a stop.
 */
internal class HoldToStop(val armMs: Long = ARM_MS, val fillMs: Long = FILL_MS) {
    enum class State { IDLE, PRESSED, FILLING, FIRED, DRAGGING }

    /** [STOP]: stop now (the hold closed on this release); [STOPPED]: it already stopped while held. */
    enum class Release { TAP, CANCELLED, DRAG, STOP, STOPPED, NONE }

    var state = State.IDLE
        private set

    private var downAt = 0L

    fun down(now: Long) {
        state = State.PRESSED
        downAt = now
    }

    /** The finger moved past the slop: a drag from here on. */
    fun moved() {
        if (state == State.PRESSED || state == State.FILLING) state = State.DRAGGING
    }

    /** True exactly once: when the hold has lasted long enough to stop. */
    fun tick(now: Long): Boolean {
        if (state != State.PRESSED && state != State.FILLING) return false
        val held = now - downAt
        if (held >= armMs + fillMs) {
            state = State.FIRED
            return true
        }
        if (held >= armMs) state = State.FILLING
        return false
    }

    /** The ring, 0–1 (0 until [armMs]). */
    fun progress(now: Long): Float = when (state) {
        State.PRESSED, State.FILLING -> ((now - downAt - armMs).toFloat() / fillMs).coerceIn(0f, 1f)
        State.FIRED -> 1f
        else -> 0f
    }

    /** When [tick] next has something to do; null when nothing is pressed. */
    fun nextAt(): Long? = when (state) {
        State.PRESSED -> downAt + armMs
        State.FILLING -> downAt + armMs + fillMs
        else -> null
    }

    fun up(now: Long): Release {
        // A frame that would have closed the ring may never have come (a busy main thread).
        val closedNow = tick(now)
        val r = when (state) {
            State.PRESSED -> Release.TAP
            State.FILLING -> Release.CANCELLED
            State.DRAGGING -> Release.DRAG
            State.FIRED -> if (closedNow) Release.STOP else Release.STOPPED
            State.IDLE -> Release.NONE
        }
        state = State.IDLE
        return r
    }

    fun cancel() {
        state = State.IDLE
    }

    companion object {
        /** Under the system's long-press timeout (400 ms): a held finger shows the ring promptly. */
        const val ARM_MS = 300L

        /** The ring's fill: a full second from touch to stop, long enough not to happen by accident. */
        const val FILL_MS = 700L
    }
}

/**
 * The confirm and handoff cards' windows: nearly the display's width, capped so a sentence keeps a
 * readable measure on a tablet. The width is measured from the window the manager laid out (see
 * ControlOverlay.fitCardWidth), never from the context's configuration, which can still describe
 * the previous rotation for a moment after a cold start.
 */
internal object CardMetrics {
    /** Window cap of the confirm card and of the handoff card, in dp. */
    const val CONFIRM_DP = 472
    const val HANDOFF_DP = 492

    /** The window width in px for a display [displayW] px wide ([density] as DisplayMetrics has it). */
    fun windowWidthPx(displayW: Int, density: Float, capDp: Int): Int =
        minOf(displayW - (12 * density).roundToInt(), (capDp * density).roundToInt())
}

/** How long a task has run, as the preview's second line shows it: 0:42, 12:05, 1:02:03. */
internal object Elapsed {
    fun format(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000)
        val h = total / 3600
        val m = total / 60 % 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

}

internal object ScreenWindow {
    /** The view's width in its two sizes; its height follows the background screen's shape. */
    const val SMALL_DP = 116
    const val LARGE_DP = 176

    /** Frame round the view, the footer's height and the surface's corner. */
    const val FRAME_DP = 5
    const val FOOTER_DP = 64
    const val RADIUS_DP = 22
    const val VIEW_RADIUS_DP = 17

    /** Default height (the window's centre) as a share of the safe area: upper half, clear of a confirm card. */
    const val CENTRE = 0.4f

    /** Height ÷ width of a background screen whose shape isn't known yet (a 9 : 20 phone). */
    const val DEFAULT_ASPECT = 20f / 9f

    /** The view's height for [widthPx] at the frame's [aspect] (height ÷ width), within [maxPx]. */
    fun viewHeight(widthPx: Int, aspect: Float, maxPx: Int): Int {
        val a = if (aspect.isFinite() && aspect > 0.5f && aspect < 4f) aspect else DEFAULT_ASPECT
        return (widthPx * a).roundToInt().coerceAtMost(maxPx).coerceAtLeast(widthPx / 2)
    }

    /** The window's left: against [side] of the safe area, [edge] px in. */
    fun left(side: Side, area: SafeArea, windowW: Int, edge: Int): Int =
        if (side == Side.LEFT) area.left + edge else area.screenW - area.right - edge - windowW

    /** The window's top for a centre at [fraction] of the safe area, kept inside it [gap] px from each bar. */
    fun top(fraction: Float, area: SafeArea, windowH: Int, gap: Int): Int {
        val lo = area.top + gap
        val hi = area.screenH - area.bottom - gap - windowH
        val centre = area.top + (area.screenH - area.top - area.bottom) * fraction
        return (centre - windowH / 2f).roundToInt().coerceIn(lo, maxOf(lo, hi))
    }

    /** The share of the safe area a window [windowH] tall at [top] has its centre at. */
    fun fractionFor(top: Int, area: SafeArea, windowH: Int): Float {
        val room = (area.screenH - area.top - area.bottom).coerceAtLeast(1)
        return ((top + windowH / 2f - area.top) / room).coerceIn(0f, 1f)
    }

    /** The side a window dropped with its left at [left] goes to: the nearer one, or the way it was flung. */
    fun sideFor(left: Int, windowW: Int, screenW: Int, velocityX: Float): Side = when {
        velocityX > FLING -> Side.RIGHT
        velocityX < -FLING -> Side.LEFT
        left + windowW / 2 < screenW / 2 -> Side.LEFT
        else -> Side.RIGHT
    }

    private const val FLING = 1200f
}
