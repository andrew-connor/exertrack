package com.exertrack.app.engine

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow

enum class Phase { IDLE, LEAD_IN, EXERCISE, REST, FINISHED }

/** Time source, abstracted so the engine can be unit-tested. */
interface Clock {
    /** Monotonic milliseconds (SystemClock.elapsedRealtime in production). */
    fun elapsedRealtime(): Long
    /** Epoch milliseconds (System.currentTimeMillis in production). */
    fun wallTime(): Long
}

/**
 * Everything the UI and the service need to render the current session. Immutable; the engine
 * publishes a new copy on every change and on every ticker tick while a clock runs.
 */
data class SessionState(
    val workout: Workout? = null,
    val sessionId: String? = null,
    val phase: Phase = Phase.IDLE,
    val paused: Boolean = false,
    /** True while a spoken announcement plays and the phase's clock is held at its full value. */
    val announcing: Boolean = false,
    /** Step that is running (EXERCISE, REST) or about to run (LEAD_IN). Rests are steps like exercises. */
    val stepIndex: Int = 0,
    /** Milliseconds left in the current countdown (LEAD_IN, a timed EXERCISE or REST); null otherwise. Frozen while paused. */
    val remainingMs: Long? = null,
    /** Milliseconds spent in the current phase, excluding paused time. */
    val phaseElapsedMs: Long = 0,
    /** Steps that are over, rests included (clock reached zero, tapped, or Skip). */
    val completedSteps: Set<Int> = emptySet(),
    /** Epoch ms when the session started; null when IDLE. */
    val startedAtWall: Long? = null,
    /** Wall-clock milliseconds since the session started, pauses included. */
    val totalElapsedMs: Long = 0,
    /** Milliseconds spent paused during this session. */
    val pausedMs: Long = 0,
    /** The log entry for the session that just ended (FINISHED only); the completion dialog edits its notes. */
    val finishedEntry: LogEntry? = null,
    /**
     * The exercise a session note made now belongs to: the exercise that is running, or between
     * exercises the one that ran last. Null before the first exercise starts and outside a session.
     */
    val noteTarget: StepRef? = null,
) {
    val rows: List<WorkoutRow> get() = workout?.rows ?: emptyList()
    val rounds: Int get() = workout?.rounds ?: 1
    val totalSteps: Int get() = workout?.totalSteps ?: 0
    val rowIndex: Int get() = if (rows.isEmpty()) 0 else stepIndex % rows.size
    /** 0-based round of [stepIndex]. */
    val round: Int get() = if (rows.isEmpty()) 0 else stepIndex / rows.size
    val currentRow: WorkoutRow? get() = rows.getOrNull(rowIndex)
    /** The step of the exercise that is running or comes up next: during a rest, the exercise after it. */
    val exerciseStep: Int get() = workout?.exerciseStepFrom(stepIndex) ?: stepIndex
    private val exerciseRowIndex: Int get() = if (rows.isEmpty()) 0 else exerciseStep % rows.size
    val exerciseRow: WorkoutRow? get() = rows.getOrNull(exerciseRowIndex)?.takeIf { !it.isRest }
    /** 1-based position of [exerciseRow] among the workout's exercises; 0 when it has none. */
    val exerciseNumber: Int get() = workout?.exerciseNumber(exerciseRowIndex) ?: 0
    /** 0-based round of [exerciseStep]. */
    val exerciseRound: Int get() = if (rows.isEmpty()) 0 else exerciseStep / rows.size
    val isActive: Boolean get() = phase != Phase.IDLE && phase != Phase.FINISHED
    val hasCountdown: Boolean get() = remainingMs != null
    /** True when a clock is counting down right now (drives the wake lock and the ticker). */
    val isCountingDown: Boolean get() = isActive && hasCountdown && !paused
    val isUntimedExercise: Boolean get() = phase == Phase.EXERCISE && (currentRow?.isUntimed ?: false)
    /** A rest without a length: it counts up until the user taps. */
    val isUntimedRest: Boolean get() = phase == Phase.REST && (currentRow?.isUntimed ?: false)
    /** Seconds to show on the big clock for a countdown: ceil(remaining / 1000). */
    val remainingSec: Int get() = remainingMs?.let { ((it + 999) / 1000).toInt() } ?: 0
    /** Exercises completed, over all rounds; rests are not counted. */
    val completedCount: Int get() = if (rows.isEmpty()) 0 else completedSteps.count { !rows[it % rows.size].isRest }

    /** Sum of the timed exercises and rests still ahead, with what is left on the clock for the current one. */
    fun estimatedRemainingSec(): Int {
        if (phase == Phase.FINISHED) return 0
        val start = if (phase == Phase.IDLE) 0 else stepIndex
        var total = if (isActive) remainingSec else 0
        for (step in start until totalSteps) {
            val running = step == start && (phase == Phase.EXERCISE || phase == Phase.REST)
            if (!running) total += rows[step % rows.size].durationSec ?: 0
        }
        return total
    }
}

/** What the engine persists so an interrupted session can be resumed (paused) after process death. */
data class SessionSnapshot(
    val sessionId: String,
    val workoutId: String,
    val phase: Phase,
    val stepIndex: Int,
    val remainingMs: Long?,
    val phaseElapsedMs: Long,
    val completedSteps: List<Int>,
    val startedAtWall: Long,
    val pausedMs: Long,
    /** Epoch ms when this snapshot was written. */
    val savedAtWall: Long,
) {
    /** False when there is nothing to go back to; the session can then only be closed in the log. */
    val canResume: Boolean get() = phase != Phase.IDLE && phase != Phase.FINISHED
}
