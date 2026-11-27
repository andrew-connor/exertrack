package com.exertrack.app.engine

import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentEnd
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.StepRef

/**
 * Records a session's timeline for [WorkoutEngine]: one [Segment] per stretch of the session
 * (get ready, announcement, exercise, rest, wait, pause). Lengths come from the monotonic clock,
 * times of day from the wall clock.
 *
 * The engine reports what happens; this class decides what is open:
 * - [phaseEntered] closes everything and remembers the new phase; its segment opens at
 *   [clockStarted], which is right away unless an announcement holds the clock first
 *   ([announceStarted] / [announceEnded]).
 * - [paused] / [resumed] open and close a pause segment; time paused is added to the segment it
 *   interrupted. A pause during an announcement ends the announcement, and the phase's clock
 *   starts on [resumed].
 */
internal class Timeline(private val clock: Clock) {

    private inner class Open(
        val kind: SegmentKind,
        val step: Int,
        val ref: StepRef,
        var plannedMs: Long?,
    ) {
        val startedAtWall: Long = clock.wallTime()
        val startedAtMono: Long = clock.elapsedRealtime()
        var pausedMs: Long = 0L

        fun lengthMs(nowMono: Long): Long = (nowMono - startedAtMono).coerceAtLeast(0L)

        fun toSegment(nowMono: Long, nowWall: Long, endedBy: SegmentEnd?, runningPauseMs: Long = 0L): Segment {
            val paused = if (kind == SegmentKind.PAUSE) 0L else pausedMs + runningPauseMs
            return Segment(
                kind = kind,
                step = step,
                ref = ref,
                startedAt = startedAtWall,
                endedAt = if (endedBy == null) null else nowWall.coerceAtLeast(startedAtWall),
                plannedMs = plannedMs,
                activeMs = (lengthMs(nowMono) - paused).coerceAtLeast(0L),
                pausedMs = paused,
                endedBy = endedBy,
            )
        }
    }

    private val closed = ArrayList<Segment>()
    /** The running phase segment or the announcement holding it. */
    private var main: Open? = null
    private var pause: Open? = null

    private var phaseKind: SegmentKind? = null
    private var phaseStep = 0
    private var phaseRef: StepRef? = null
    private var phasePlannedMs: Long? = null
    /** How much of the phase had already run before its segment opened (a session resumed after the app was closed). */
    private var phaseOffsetMs = 0L

    /** The exercise that ran most recently (the session-note target between exercises). */
    var lastExercise: StepRef? = null
        private set

    /** True when the current phase's clock has started (its segment is open). */
    val phaseClockStarted: Boolean get() = main?.let { it.kind != SegmentKind.ANNOUNCE } ?: false

    /** Start over, optionally from segments recorded earlier in the same session. */
    fun reset(existing: List<Segment> = emptyList()) {
        closed.clear()
        closed.addAll(existing)
        main = null
        pause = null
        phaseKind = null
        phaseRef = null
        phasePlannedMs = null
        phaseOffsetMs = 0L
        lastExercise = existing.lastOrNull { it.kind == SegmentKind.EXERCISE }?.ref
    }

    /**
     * Continue a session after the app was closed: segments still open in [saved] are closed as
     * of [savedAt] (the last time they were written), and the time from then until now is
     * recorded as an "App closed" segment belonging to [step].
     */
    fun restore(saved: List<Segment>, savedAt: Long, step: Int, ref: StepRef) {
        reset(closeOpen(saved, savedAt))
        val nowWall = clock.wallTime()
        val gapStart = savedAt.coerceAtMost(nowWall)
        closed += Segment(
            kind = SegmentKind.APP_CLOSED,
            step = step,
            ref = ref,
            startedAt = gapStart,
            endedAt = nowWall,
            plannedMs = null,
            activeMs = nowWall - gapStart,
            endedBy = SegmentEnd.REOPENED,
        )
    }

    /**
     * The engine entered a new phase: close everything open with [cause]. [plannedMs] is the
     * phase's full length; [offsetMs] is how much of it already ran before (a phase continued
     * after the app was closed), so its new segment is planned for what is left.
     */
    fun phaseEntered(kind: SegmentKind, step: Int, ref: StepRef, plannedMs: Long?, cause: SegmentEnd, offsetMs: Long = 0L) {
        closeAll(cause)
        phaseKind = kind
        phaseStep = step
        phaseRef = ref
        phaseOffsetMs = offsetMs.coerceAtLeast(0L)
        phasePlannedMs = leftOf(plannedMs)
    }

    /** The phase's announcement started; the phase's clock waits for it. */
    fun announceStarted() {
        val ref = phaseRef ?: return
        closeMain(SegmentEnd.SPOKEN)
        main = Open(SegmentKind.ANNOUNCE, phaseStep, ref, null)
    }

    /** The announcement ended (finished, cut short by a tap, or timed out). */
    fun announceEnded(cause: SegmentEnd) {
        if (main?.kind == SegmentKind.ANNOUNCE) closeMain(cause)
    }

    /** The current phase's clock started: open its segment (once). */
    fun clockStarted() {
        val kind = phaseKind ?: return
        val ref = phaseRef ?: return
        if (phaseClockStarted) return
        closeMain(SegmentEnd.SPOKEN)
        main = Open(kind, phaseStep, ref, phasePlannedMs)
        if (kind == SegmentKind.EXERCISE) lastExercise = ref
    }

    /** The full planned length of the current phase changed (the workout was edited mid-phase). */
    fun plannedChanged(plannedMs: Long?) {
        val left = leftOf(plannedMs)
        phasePlannedMs = left
        main?.takeIf { it.kind == phaseKind }?.plannedMs = left
    }

    private fun leftOf(plannedMs: Long?): Long? = plannedMs?.let { (it - phaseOffsetMs).coerceAtLeast(0L) }

    fun paused() {
        if (pause != null) return
        val ref = phaseRef ?: return
        if (main?.kind == SegmentKind.ANNOUNCE) closeMain(SegmentEnd.PAUSED)
        pause = Open(SegmentKind.PAUSE, phaseStep, ref, null)
    }

    /** The pause ended with a resume; the phase's clock starts now if it never did. */
    fun resumed() {
        closePause(SegmentEnd.RESUMED)
        clockStarted()
    }

    /** Close everything open (the session ended). */
    fun ended(cause: SegmentEnd) {
        closeAll(cause)
        phaseKind = null
    }

    /** Every segment so far, in start order; open ones carry their length up to now and no end. */
    fun segments(): List<Segment> {
        val nowMono = clock.elapsedRealtime()
        val nowWall = clock.wallTime()
        val runningPause = pause?.lengthMs(nowMono) ?: 0L
        val open = listOfNotNull(
            main?.toSegment(nowMono, nowWall, endedBy = null, runningPauseMs = runningPause),
            pause?.toSegment(nowMono, nowWall, endedBy = null),
        )
        return (closed + open).sortedBy { it.startedAt }
    }

    // ---- internals ----

    private fun closeAll(cause: SegmentEnd) {
        closePause(cause)
        closeMain(cause)
    }

    private fun closePause(cause: SegmentEnd) {
        val p = pause ?: return
        val nowMono = clock.elapsedRealtime()
        closed += p.toSegment(nowMono, clock.wallTime(), cause)
        main?.let { it.pausedMs += p.lengthMs(nowMono) }
        pause = null
    }

    private fun closeMain(cause: SegmentEnd) {
        val m = main ?: return
        val nowMono = clock.elapsedRealtime()
        main = null
        // An announcement that ended the moment it began (speech unavailable) is not worth a line.
        if (m.kind == SegmentKind.ANNOUNCE && m.lengthMs(nowMono) == 0L) return
        closed += m.toSegment(nowMono, clock.wallTime(), cause)
    }

    companion object {
        /**
         * [segments] with every open segment closed as "App closed" at [savedAt], for a session
         * that ended because the app was closed (or is being resumed after that).
         */
        fun closeOpen(segments: List<Segment>, savedAt: Long): List<Segment> = segments.map { s ->
            if (s.endedAt != null) s else s.copy(endedAt = savedAt.coerceAtLeast(s.startedAt), endedBy = SegmentEnd.APP_CLOSED)
        }
    }
}
