package com.exertrack.app.engine

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.SegmentEnd
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.data.Settings
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import com.exertrack.app.data.newId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.TimeZone

/**
 * The workout state machine. See docs/DESIGN.md for the phase table. All methods must be called
 * from a single thread (the main thread in the app; the test thread in unit tests).
 */
class WorkoutEngine(
    private val clock: Clock,
    private val cues: Cues,
    private val store: SessionStore,
    private val settings: () -> Settings,
    private val scope: CoroutineScope,
    private val zoneId: () -> String = { TimeZone.getDefault().id },
) {
    companion object {
        const val TICK_MS = 100L
        const val DEBOUNCE_MS = 600L
        const val SNAPSHOT_EVERY_MS = 5_000L
        /** A held countdown starts anyway if the speech engine never reports the announcement done. */
        const val ANNOUNCE_TIMEOUT_MS = 8_000L
        /** A rest longer than this announces the exercise again when it ends. */
        const val REANNOUNCE_AFTER_REST_SEC = 15
    }

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    // ---- internal session bookkeeping ----
    private var workout: Workout? = null
    private var sessionId: String? = null
    private var phase: Phase = Phase.IDLE
    private var stepIndex = 0
    private var paused = false
    /** Length of the current countdown; null for count-up phases (an untimed EXERCISE or REST). */
    private var phaseDurationMs: Long? = null
    private var phaseElapsedBeforeSegment = 0L
    private var segmentStartedAt = 0L
    private var pauseStartedAt: Long? = null
    private var pausedMsAccum = 0L
    private var startedAtWall: Long? = null
    private val completed = LinkedHashSet<Int>()
    /** When the big button last changed its meaning by itself (a clock or an announcement ran out) or by being tapped. */
    private var lastChangeAt = Long.MIN_VALUE / 2
    private var lastTickSecond = -1
    private var lastSnapshotAt = 0L
    private var logEntry: LogEntry? = null
    private var finishedEntry: LogEntry? = null
    private var tickerJob: Job? = null

    // ---- timeline: every stretch of the session, saved beside the log entry ----
    private val timeline = Timeline(clock)
    /**
     * Why the segment that is open now will end when the next transition happens. Set by every
     * public entry point before it changes phase.
     */
    private var endCause = SegmentEnd.TIMER

    // ---- announcement hold: a countdown waits for its spoken announcement to finish ----
    private var holding = false
    private var holdToken = 0
    private var holdStartedAt = 0L
    /** The GO chime that marks the start of a held exercise, played when the hold is released. */
    private var pendingGoChime = false
    /** How the current announcement ends when its hold is released (a tap or the timeout override "finished"). */
    private var holdEndCause = SegmentEnd.SPOKEN

    private val rows: List<WorkoutRow> get() = workout?.rows ?: emptyList()
    private val totalSteps: Int get() = workout?.totalSteps ?: 0
    private fun rowAt(step: Int): WorkoutRow? = if (rows.isEmpty()) null else rows[step % rows.size]
    private val WorkoutRow.durationMs: Long? get() = durationSec?.takeIf { it > 0 }?.let { it * 1000L }
    private val Workout.leadInMs: Long? get() = leadInSec.takeIf { it > 0 }?.let { it * 1000L }
    /** Exercises over so far, for the log; rests are steps too but not counted. */
    private val completedExercises: Int get() = completed.count { it < totalSteps && rowAt(it)?.isRest == false }
    private val isActive: Boolean get() = phase != Phase.IDLE && phase != Phase.FINISHED
    private val running: Boolean get() = isActive && !paused && !holding

    // ---- public API ----

    /** Show [workout] in IDLE. Ignored while a session for another workout is active. */
    fun load(workout: Workout) {
        if (isActive && this.workout?.id != workout.id) return
        if (isActive) { updateWorkout(workout); return }
        if (phase == Phase.FINISHED && this.workout?.id == workout.id) {
            // Same workout re-opened after it finished: keep the completion dialog until Save.
            this.workout = workout
            publish()
            return
        }
        // IDLE, or FINISHED for a different workout: that session is already closed in the log,
        // so drop it and show the requested workout in IDLE.
        this.workout = workout
        resetInternals()
        publish()
    }

    /** Swap in an edited copy of the current workout, adjusting a running clock if its row changed. */
    fun updateWorkout(workout: Workout) {
        // No exercise left, so nothing can run on. The session stays in the log, counted in the workout as it was.
        if (workout.totalSteps == 0) endSession(keepLog = true)
        this.workout = workout
        if (!isActive) { publish(); return }
        endCause = SegmentEnd.EDITED
        val step = stepIndex.coerceAtMost(totalSteps - 1)
        val row = rowAt(step)!!
        if (step != stepIndex || row.isRest != (phase == Phase.REST)) {
            // The running row was turned into a rest, or back: start it over as what it is now.
            startAt(step)
            return
        }
        val newDuration = if (phase == Phase.LEAD_IN) workout.leadInMs else row.durationMs
        if (newDuration != phaseDurationMs) {
            phaseDurationMs = newDuration
            timeline.plannedChanged(newDuration)
            val over = newDuration != null && newDuration <= phaseElapsedMs(clock.elapsedRealtime())
            if (phase == Phase.LEAD_IN) {
                if (newDuration == null || over) { enterExercise(step, announce = false); return }
            } else {
                if (over) { completeStep(); return }
                if (newDuration == null && paused) resume()
            }
        }
        // The remaining time and the timeline's planned length may have changed: save them now.
        writeSnapshot(force = true)
        ensureTicker()
        publish()
    }

    /** The big button. */
    fun primaryTap() {
        // The button just changed under the thumb, or this is the second half of a double tap: an
        // untimed exercise must not be over before it began.
        if (clock.elapsedRealtime() - lastChangeAt < DEBOUNCE_MS) return
        if (holding) {
            // Tapping during the announcement skips the rest of it and starts the clock now.
            holdEndCause = SegmentEnd.TAP
            cues.stopSpeaking()
            releaseHold(holdToken)
            return
        }
        when (phase) {
            Phase.IDLE -> {
                startSession(0)
                lastChangeAt = clock.elapsedRealtime()
            }
            Phase.LEAD_IN -> togglePause()
            Phase.EXERCISE, Phase.REST -> if (phaseDurationMs != null) {
                togglePause()
            } else {
                endCause = if (phase == Phase.REST) SegmentEnd.TAP else SegmentEnd.DONE
                completeStep()
                lastChangeAt = clock.elapsedRealtime()
            }
            Phase.FINISHED -> {}
        }
    }

    /** End the current exercise or rest now and go on with the next one. */
    fun skip() {
        endCause = SegmentEnd.SKIP
        when (phase) {
            Phase.LEAD_IN -> enterExercise(stepIndex, announce = false)
            Phase.EXERCISE, Phase.REST -> completeStep()
            else -> {}
        }
    }

    /** Go back one step, exercise or rest (or restart the first). */
    fun back() {
        if (!isActive) return
        endCause = SegmentEnd.BACK
        startAt((stepIndex - 1).coerceAtLeast(0))
    }

    /** Jump to any step, starting a session first if needed. */
    fun jumpTo(step: Int) {
        if (totalSteps == 0 || phase == Phase.FINISHED) return
        val target = step.coerceIn(0, totalSteps - 1)
        endCause = SegmentEnd.JUMP
        if (phase == Phase.IDLE) startSession(target) else startAt(target)
    }

    fun pause() {
        if (!isActive || paused || phaseDurationMs == null) return
        val now = clock.elapsedRealtime()
        if (holding) {
            // The clock never started; keep the pending GO chime for the resume.
            cancelHold()
        } else {
            phaseElapsedBeforeSegment += now - segmentStartedAt
        }
        paused = true
        pauseStartedAt = now
        timeline.paused()
        cues.stopSpeaking()
        updateLog()
        writeSnapshot(force = true)
        publish()
    }

    fun resume() {
        if (!isActive || !paused) return
        val now = clock.elapsedRealtime()
        pausedMsAccum += now - (pauseStartedAt ?: now)
        pauseStartedAt = null
        paused = false
        segmentStartedAt = now
        timeline.resumed()
        // Do not replay the warning tick for the second already on screen; a fresh countdown
        // (setPhase) still starts from -1.
        lastTickSecond = phaseDurationMs?.let { ((it - phaseElapsedBeforeSegment + 999) / 1000).toInt() } ?: -1
        if (pendingGoChime) {
            pendingGoChime = false
            cues.chime(ChimeKind.GO)
        }
        ensureTicker()
        writeSnapshot(force = true)
        publish()
    }

    fun togglePause() { if (paused) resume() else pause() }

    /**
     * End the session early. With [keepLog] the log entry is closed as STOPPED and the engine
     * moves to FINISHED (the completion dialog collects notes); otherwise the entry is deleted
     * and the engine returns to IDLE.
     */
    fun endSession(keepLog: Boolean) {
        if (!isActive) return
        if (keepLog) {
            endCause = SegmentEnd.ENDED
            finish(SessionStatus.STOPPED)
        } else {
            // Drop any announcement hold first: stopping speech completes its callback at once,
            // which must not release the hold (GO chime, a running clock) of a discarded session.
            cancelHold()
            pendingGoChime = false
            cues.stopSpeaking()
            logEntry?.let { store.deleteLog(it.id) }
            stopTicker()
            store.saveSnapshot(null)
            resetInternals()
            publish()
        }
    }

    /** Dismiss the FINISHED state and return to IDLE with the same workout loaded. */
    fun acknowledgeFinished() {
        if (phase != Phase.FINISHED) return
        resetInternals()
        publish()
    }

    /** Restore an interrupted session, paused, from its snapshot. */
    fun restore(snapshot: SessionSnapshot, workout: Workout) {
        this.workout = workout
        if (workout.totalSteps == 0 || !snapshot.canResume) {
            discardSnapshot(snapshot)
            return
        }
        resetInternals()
        val now = clock.elapsedRealtime()
        val wallNow = clock.wallTime()
        sessionId = snapshot.sessionId
        startedAtWall = snapshot.startedAtWall
        completed.addAll(snapshot.completedSteps.filter { it in 0 until totalSteps })
        stepIndex = snapshot.stepIndex.coerceIn(0, totalSteps - 1)
        val row = rowAt(stepIndex)!!
        phase = when {
            row.isRest -> Phase.REST
            snapshot.phase == Phase.LEAD_IN && workout.leadInMs != null -> Phase.LEAD_IN
            else -> Phase.EXERCISE
        }
        phaseDurationMs = if (phase == Phase.LEAD_IN) workout.leadInMs else row.durationMs
        phaseElapsedBeforeSegment = snapshot.phaseElapsedMs.coerceAtLeast(0)
        // time since the snapshot was written counts as paused time
        pausedMsAccum = snapshot.pausedMs + (wallNow - snapshot.savedAtWall).coerceAtLeast(0)
        logEntry = store.findLog(snapshot.sessionId) ?: LogEntry(
            id = snapshot.sessionId,
            workoutId = workout.id,
            workoutName = workout.name,
            startedAt = snapshot.startedAtWall,
            zoneId = zoneId(),
            totalSteps = workout.totalExercises,
            rounds = workout.rounds,
            rowCount = workout.exerciseCount,
        )
        if (phaseDurationMs != null) {
            paused = true
            pauseStartedAt = now
            segmentStartedAt = now
        } else {
            paused = false
            segmentStartedAt = now
        }
        // The timeline so far comes back from its file; the time the app was closed becomes an
        // "App closed" segment and the interrupted phase continues in a new segment.
        refAt(stepIndex)?.let { ref ->
            val details = store.findDetails(snapshot.sessionId)
            val savedAt = details?.savedAt?.takeIf { it > 0 } ?: snapshot.savedAtWall
            timeline.restore(details?.segments ?: emptyList(), savedAt, stepIndex, ref)
            timeline.phaseEntered(
                segmentKind(phase), stepIndex, ref, phaseDurationMs, SegmentEnd.REOPENED,
                offsetMs = phaseElapsedBeforeSegment,
            )
            if (paused) timeline.paused() else timeline.clockStarted()
        }
        cues.prepare()
        updateLog()
        writeSnapshot(force = true)
        ensureTicker()
        publish()
    }

    /**
     * The session is not resumed: close its log entry as INTERRUPTED and clear the snapshot. What it
     * completed is already in the entry, which is kept up to date with every step.
     */
    fun discardSnapshot(snapshot: SessionSnapshot) {
        val entry = store.findLog(snapshot.sessionId)
        if (entry != null && entry.status == SessionStatus.IN_PROGRESS) {
            store.upsertLog(
                entry.copy(
                    status = SessionStatus.INTERRUPTED,
                    finishedAt = snapshot.savedAtWall,
                    elapsedSec = ((snapshot.savedAtWall - entry.startedAt) / 1000).toInt().coerceAtLeast(0),
                    pausedSec = nearestSec(snapshot.pausedMs),
                )
            )
        }
        store.findDetails(snapshot.sessionId)?.let { d ->
            if (d.segments.any { it.endedAt == null }) {
                val savedAt = d.savedAt.takeIf { it > 0 } ?: snapshot.savedAtWall
                store.saveTimeline(snapshot.sessionId, Timeline.closeOpen(d.segments, savedAt), savedAt)
            }
        }
        store.saveSnapshot(null)
        if (!isActive) { resetInternals(); publish() }
    }

    /**
     * Advance clocks and republish. Called by the internal ticker ten times a second whenever a
     * session is active (also while paused or counting up, so elapsed times stay live); public so
     * tests can drive it.
     */
    fun tick() {
        if (!isActive) return
        val now = clock.elapsedRealtime()
        if (holding && now - holdStartedAt >= ANNOUNCE_TIMEOUT_MS) {
            holdEndCause = SegmentEnd.TIMEOUT
            cues.stopSpeaking()
            releaseHold(holdToken)
            return
        }
        val duration = phaseDurationMs
        if (running && duration != null) {
            val remaining = duration - phaseElapsedMs(now)
            if (remaining <= 0) {
                endCause = SegmentEnd.TIMER
                if (phase == Phase.LEAD_IN) enterExercise(stepIndex, announce = false) else completeStep(onTime = true)
                lastChangeAt = now
                return
            }
            val sec = ((remaining + 999) / 1000).toInt()
            if (sec in 1..3 && sec != lastTickSecond && settings().warningTicks) {
                val elapsed = phaseElapsedMs(now)
                if (phase == Phase.LEAD_IN || elapsed >= 300) cues.chime(ChimeKind.TICK)
            }
            lastTickSecond = sec
        }
        // Also while paused: if the app is closed mid-pause, the pause keeps the length it had at
        // the last save instead of being recorded as App closed from the moment it began.
        if (running || paused) writeSnapshot(force = false)
        publish()
    }

    // ---- transitions ----

    private fun startSession(step: Int) {
        val w = workout ?: return
        if (w.totalSteps == 0) return
        resetInternals()
        val wallNow = clock.wallTime()
        sessionId = newId()
        startedAtWall = wallNow
        store.touchWorkoutUsed(w.id, wallNow)
        logEntry = LogEntry(
            id = sessionId!!,
            workoutId = w.id,
            workoutName = w.name,
            startedAt = wallNow,
            zoneId = zoneId(),
            totalSteps = w.totalExercises,
            rounds = w.rounds,
            rowCount = w.exerciseCount,
        ).also { store.upsertLog(it) }
        cues.prepare()
        startAt(step)
    }

    /** Start [step] from a standstill (Start, Back, Start from here): an exercise gets its "get ready" first. */
    private fun startAt(step: Int) {
        val w = workout ?: return
        val row = rowAt(step) ?: return
        val leadMs = w.leadInMs
        when {
            row.isRest -> enterRest(step)
            leadMs == null -> enterExercise(step, announce = true)
            else -> {
                setPhase(Phase.LEAD_IN, step, leadMs)
                announce("${row.name}, ${spokenDuration(row)}", goChimeOnRelease = false)
                afterTransition()
            }
        }
    }

    /** With [announce] the announcement comes first; the GO chime and the clock follow once it is done. */
    private fun enterExercise(step: Int, announce: Boolean) {
        val row = rowAt(step) ?: return
        setPhase(Phase.EXERCISE, step, row.durationMs)
        if (announce) {
            announce("${row.name}, ${spokenDuration(row)}", goChimeOnRelease = true)
        } else {
            cues.chime(ChimeKind.GO)
        }
        afterTransition()
    }

    private fun enterRest(step: Int) {
        val rest = rowAt(step) ?: return
        val sec = rest.durationSec?.takeIf { it > 0 }
        setPhase(Phase.REST, step, rest.durationMs)
        val next = rowAt(step + 1)?.takeIf { !it.isRest }?.let { "Next: ${it.name}, ${spokenDuration(it)}." }
        if (sec != null) {
            announce(listOfNotNull("Rest, ${spokenSeconds(sec)}.", next).joinToString(" "), goChimeOnRelease = false)
        } else {
            speakIfEnabled(listOfNotNull("Rest.", next, "Tap when ready.").joinToString(" "), interrupt = true)
        }
        afterTransition()
    }

    /** The current exercise or rest is over: roll into the next one, or finish. [onTime] when its clock ran out. */
    private fun completeStep(onTime: Boolean = false) {
        val row = rowAt(stepIndex) ?: return
        completed.add(stepIndex)
        val nextStep = stepIndex + 1
        val next = if (nextStep < totalSteps) rowAt(nextStep) else null
        // From one exercise straight into another without speech between them, the DONE and GO
        // chimes would sound at once: GO alone says both.
        val goFollowsAtOnce = next != null && !next.isRest && !settings().speechEnabled
        if (!row.isRest && !goFollowsAtOnce) cues.chime(ChimeKind.DONE)
        when {
            next == null -> finish(SessionStatus.COMPLETED)
            next.isRest -> enterRest(nextStep)
            else -> {
                // What a short rest said when it began is recent enough; otherwise the exercise is
                // announced (clock held) before the GO chime.
                val justAnnounced = row.isRest && onTime && (row.durationSec ?: 0) <= REANNOUNCE_AFTER_REST_SEC
                enterExercise(nextStep, announce = !justAnnounced)
            }
        }
    }

    private fun finish(status: SessionStatus) {
        val now = clock.elapsedRealtime()
        cancelHold()
        pendingGoChime = false
        if (paused) {
            pausedMsAccum += now - (pauseStartedAt ?: now)
            pauseStartedAt = null
            paused = false
        }
        stopTicker()
        timeline.ended(endCause)
        sessionId?.let { store.saveTimeline(it, timeline.segments(), clock.wallTime()) }
        phase = Phase.FINISHED
        phaseDurationMs = null
        val wallNow = clock.wallTime()
        val entry = (currentLogEntry() ?: return).copy(
            status = status,
            finishedAt = wallNow,
            elapsedSec = totalElapsedSec(wallNow),
            pausedSec = nearestSec(pausedMsAccum),
            completedSteps = completedExercises,
            totalSteps = workout?.totalExercises ?: 0,
        )
        store.upsertLog(entry)
        finishedEntry = entry
        logEntry = null
        store.saveSnapshot(null)
        if (status == SessionStatus.COMPLETED) {
            cues.chime(ChimeKind.COMPLETE)
            speakIfEnabled("Workout complete", interrupt = true)
        } else {
            cues.stopSpeaking()
        }
        publish()
    }

    private fun setPhase(newPhase: Phase, step: Int, durationMs: Long?) {
        val now = clock.elapsedRealtime()
        cancelHold()
        pendingGoChime = false
        if (paused) {
            pausedMsAccum += now - (pauseStartedAt ?: now)
            pauseStartedAt = null
            paused = false
        }
        phase = newPhase
        stepIndex = step
        phaseDurationMs = durationMs
        phaseElapsedBeforeSegment = 0L
        segmentStartedAt = now
        lastTickSecond = -1
        refAt(step)?.let { timeline.phaseEntered(segmentKind(newPhase), step, it, durationMs, endCause) }
    }

    private fun afterTransition() {
        // Without an announcement holding it, the new phase's clock is already running.
        if (!holding) timeline.clockStarted()
        updateLog()
        writeSnapshot(force = true)
        ensureTicker()
        publish()
    }

    private fun resetInternals() {
        stopTicker()
        sessionId = null
        phase = Phase.IDLE
        stepIndex = 0
        paused = false
        phaseDurationMs = null
        phaseElapsedBeforeSegment = 0L
        segmentStartedAt = 0L
        pauseStartedAt = null
        pausedMsAccum = 0L
        startedAtWall = null
        completed.clear()
        lastTickSecond = -1
        lastSnapshotAt = 0L
        logEntry = null
        finishedEntry = null
        holding = false
        holdToken++
        pendingGoChime = false
        holdEndCause = SegmentEnd.SPOKEN
        endCause = SegmentEnd.TIMER
        timeline.reset()
    }

    // ---- announcement hold ----

    /**
     * Speak [text] and hold the current phase's clock until the utterance is done (or the
     * timeout in [tick] fires). With speech disabled nothing is held: the GO chime, if requested,
     * plays immediately.
     */
    private fun announce(text: String, goChimeOnRelease: Boolean) {
        if (!settings().speechEnabled) {
            if (goChimeOnRelease) cues.chime(ChimeKind.GO)
            return
        }
        holding = true
        holdStartedAt = clock.elapsedRealtime()
        pendingGoChime = goChimeOnRelease
        holdEndCause = SegmentEnd.SPOKEN
        val token = ++holdToken
        // Speech that cannot play (muted, engine unavailable) reports done before speak() returns:
        // then nothing was announced, so no Announcement segment is recorded.
        var returned = false
        var doneAtOnce = false
        cues.speak(text, interrupt = true) { if (returned) releaseHold(token) else doneAtOnce = true }
        returned = true
        if (doneAtOnce) releaseHold(token) else timeline.announceStarted()
    }

    /** Start the held clock. Ignored for a hold that was already released or superseded. */
    private fun releaseHold(token: Int) {
        if (!holding || token != holdToken) return
        holding = false
        segmentStartedAt = clock.elapsedRealtime()
        lastChangeAt = segmentStartedAt
        lastTickSecond = -1
        timeline.announceEnded(holdEndCause)
        timeline.clockStarted()
        holdEndCause = SegmentEnd.SPOKEN
        if (pendingGoChime) {
            pendingGoChime = false
            cues.chime(ChimeKind.GO)
        }
        writeSnapshot(force = true)
        ensureTicker()
        publish()
    }

    /** Drop the current hold without starting the clock (a new phase, a pause, or the end). */
    private fun cancelHold() {
        if (!holding) return
        holding = false
        holdToken++
        cues.stopSpeaking()
    }

    // ---- helpers ----

    /** The (round, row) of [step], as the timeline and the session notes record it. */
    private fun refAt(step: Int): StepRef? {
        val w = workout ?: return null
        val row = rowAt(step) ?: return null
        return StepRef(round = step / rows.size + 1, rowId = row.id, rowName = row.name, rowNumber = w.exerciseNumber(step % rows.size))
    }

    private fun segmentKind(p: Phase): SegmentKind = when (p) {
        Phase.LEAD_IN -> SegmentKind.LEAD_IN
        Phase.REST -> SegmentKind.REST
        else -> SegmentKind.EXERCISE
    }

    private fun phaseElapsedMs(now: Long): Long =
        phaseElapsedBeforeSegment + if (running) (now - segmentStartedAt) else 0L

    private fun totalElapsedSec(wallNow: Long): Int =
        startedAtWall?.let { ((wallNow - it) / 1000).toInt().coerceAtLeast(0) } ?: 0

    private fun currentPausedMs(now: Long): Long =
        pausedMsAccum + (pauseStartedAt?.let { now - it } ?: 0L)

    /** Paused time for the log, to the nearest second like the timeline's pause segments. */
    private fun nearestSec(ms: Long): Int = ((ms.coerceAtLeast(0L) + 500L) / 1000L).toInt()

    /** The session's log entry as the store currently has it (the user may have edited its notes on the Log screen). */
    private fun currentLogEntry(): LogEntry? = logEntry?.let { store.findLog(it.id) ?: it }

    private fun updateLog() {
        val entry = currentLogEntry() ?: return
        val wallNow = clock.wallTime()
        val now = clock.elapsedRealtime()
        logEntry = entry.copy(
            elapsedSec = totalElapsedSec(wallNow),
            pausedSec = nearestSec(currentPausedMs(now)),
            completedSteps = completedExercises,
            totalSteps = workout?.totalExercises ?: 0,
        ).also { store.upsertLog(it) }
    }

    private fun writeSnapshot(force: Boolean) {
        val now = clock.elapsedRealtime()
        if (!force && now - lastSnapshotAt < SNAPSHOT_EVERY_MS) return
        lastSnapshotAt = now
        val w = workout
        val id = sessionId
        if (!isActive || w == null || id == null) return
        val duration = phaseDurationMs
        val elapsed = phaseElapsedMs(now)
        store.saveSnapshot(
            SessionSnapshot(
                sessionId = id,
                workoutId = w.id,
                phase = phase,
                stepIndex = stepIndex,
                remainingMs = duration?.let { (it - elapsed).coerceAtLeast(0) },
                phaseElapsedMs = elapsed,
                completedSteps = completed.toList(),
                startedAtWall = startedAtWall ?: clock.wallTime(),
                pausedMs = currentPausedMs(now),
                savedAtWall = clock.wallTime(),
            )
        )
        store.saveTimeline(id, timeline.segments(), clock.wallTime())
    }

    private fun ensureTicker() {
        if (!isActive) { stopTicker(); return }
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun speakIfEnabled(text: String, interrupt: Boolean) {
        if (settings().speechEnabled) cues.speak(text, interrupt)
    }

    private fun publish() {
        val now = clock.elapsedRealtime()
        val wallNow = clock.wallTime()
        val duration = phaseDurationMs
        val elapsed = if (isActive) phaseElapsedMs(now) else 0L
        _state.value = SessionState(
            workout = workout,
            sessionId = sessionId,
            phase = phase,
            paused = paused,
            stepIndex = stepIndex,
            remainingMs = if (isActive) duration?.let { (it - elapsed).coerceAtLeast(0) } else null,
            phaseElapsedMs = elapsed,
            completedSteps = completed.toSet(),
            startedAtWall = startedAtWall,
            totalElapsedMs = startedAtWall?.let { (wallNow - it).coerceAtLeast(0) } ?: finishedEntry?.let { it.elapsedSec * 1000L } ?: 0L,
            pausedMs = currentPausedMs(now),
            finishedEntry = finishedEntry,
            announcing = holding,
            noteTarget = if (isActive) timeline.lastExercise else null,
        )
    }

    private fun spokenDuration(row: WorkoutRow): String {
        val sec = row.durationSec?.takeIf { it > 0 } ?: return "until done"
        return spokenSeconds(sec)
    }

    private fun spokenSeconds(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        val minutes = when (m) { 0 -> ""; 1 -> "1 minute"; else -> "$m minutes" }
        val seconds = when (s) { 0 -> ""; 1 -> "1 second"; else -> "$s seconds" }
        return listOf(minutes, seconds).filter { it.isNotEmpty() }.joinToString(" ")
    }
}
