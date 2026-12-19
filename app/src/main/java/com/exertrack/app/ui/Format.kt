package com.exertrack.app.ui

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import com.exertrack.app.engine.Phase
import com.exertrack.app.engine.SessionState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** "1 exercise", "12 exercises" */
internal fun plural(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

/** Text formatting shared by all screens. */
object Format {
    /** "m:ss" (or "h:mm:ss" from one hour). Negative values clamp to 0:00. */
    fun clock(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }

    /** Countdown display: rounds up so 40.0 s shows 0:40 and the clock reaches 0:00 exactly at the end. */
    fun countdown(ms: Long): String = clock(((ms.coerceAtLeast(0) + 999) / 1000).toInt())

    /** Count-up display: rounds down. */
    fun elapsed(ms: Long): String = clock((ms.coerceAtLeast(0) / 1000).toInt())

    /** "m:ss" (or "h:mm:ss") of milliseconds, to the nearest second. */
    fun clockMs(ms: Long): String = clock(((ms.coerceAtLeast(0) + 500) / 1000).toInt())

    /**
     * Length of one stretch of a session's timeline, to the nearest second: "45 s" under a
     * minute, otherwise "1:30" (or "1:02:03").
     */
    fun span(ms: Long): String {
        val s = ((ms.coerceAtLeast(0) + 500) / 1000).toInt()
        return if (s < 60) "$s s" else clock(s)
    }

    /** Time a logged session ran with pauses left out, as "m:ss" (or "h:mm:ss"). */
    fun active(entry: LogEntry): String = clock(entry.elapsedSec - entry.pausedSec)

    /** "Round 2 · 3. Squats", or "3. Squats" when the workout has a single round. A rest has no number. */
    fun stepLabel(ref: StepRef, rounds: Int): String {
        val name = if (ref.isRest) ref.rowName else "${ref.rowNumber}. ${ref.rowName}"
        return if (rounds > 1) "Round ${ref.round} · $name" else name
    }

    /** "45 s", "24 min", "1 h 05 min" for estimates and cards. */
    fun shortDuration(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        if (s < 60) return "$s s"
        val h = s / 3600
        val m = (s % 3600) / 60
        return if (h > 0) String.format(Locale.US, "%d h %02d min", h, m) else "$m min"
    }

    /** A row's length for cards and lists: "0:40", or without one "untimed" (an exercise) or "until you tap" (a rest). */
    fun rowDuration(row: WorkoutRow): String = when {
        !row.isUntimed -> clock(row.durationSec ?: 0)
        row.isRest -> "until you tap"
        else -> "untimed"
    }

    /** "12 exercises · 11 rests"; the rests are left out when there are none. */
    fun rowCounts(rows: List<WorkoutRow>): String {
        val rests = rows.count { it.isRest }
        val exercises = plural(rows.size - rests, "exercise")
        return if (rests == 0) exercises else "$exercises · ${plural(rests, "rest")}"
    }

    /** "12 exercises · 3 rounds · ~24 min" (rounds omitted when 1, estimate omitted when 0). */
    fun workoutSummary(workout: Workout): String {
        val parts = ArrayList<String>(3)
        parts += plural(workout.exerciseCount, "exercise")
        if (workout.rounds > 1) parts += "${workout.rounds} rounds"
        val estimate = workout.estimatedSeconds()
        if (estimate > 0) parts += "~" + shortDuration(estimate)
        return parts.joinToString(" · ")
    }

    /** "5/10": which exercise is running, or during a rest the one that comes next. */
    fun counter(state: SessionState): String {
        val count = state.workout?.exerciseCount ?: 0
        return "${if (finishedEverything(state)) count else state.exerciseNumber}/$count"
    }

    /** "Round 2 of 3", or null when the workout has a single round. */
    fun roundLabel(state: SessionState): String? {
        if (state.rounds <= 1) return null
        val r = if (finishedEverything(state)) state.rounds else state.exerciseRound + 1
        return "Round $r of ${state.rounds}"
    }

    /** "at exercise 3 of 10, Squats" or "in the rest before exercise 3 of 10, Squats", plus the round when there are several. */
    fun position(workout: Workout, step: Int): String {
        val exerciseStep = workout.exerciseStepFrom(step) ?: return "at the start"
        val rowIndex = exerciseStep % workout.rows.size
        val where = if (exerciseStep == step) "at" else "in the rest before"
        val round = if (workout.rounds > 1) " (round ${exerciseStep / workout.rows.size + 1} of ${workout.rounds})" else ""
        return "$where exercise ${workout.exerciseNumber(rowIndex)} of ${workout.exerciseCount}, ${workout.rows[rowIndex].name}$round"
    }

    /** A finished session that ran to the end; a stopped one keeps showing where it stopped. */
    private fun finishedEverything(state: SessionState): Boolean =
        state.phase == Phase.FINISHED && state.completedCount >= (state.workout?.totalExercises ?: 0)

    private val dateFmt = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US)
    private val timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val isoDate = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val isoTime = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    private fun zone(zoneId: String): ZoneId = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())

    fun date(epochMs: Long, zoneId: String = ZoneId.systemDefault().id): String =
        Instant.ofEpochMilli(epochMs).atZone(zone(zoneId)).format(dateFmt)

    fun time(epochMs: Long, zoneId: String = ZoneId.systemDefault().id): String =
        Instant.ofEpochMilli(epochMs).atZone(zone(zoneId)).format(timeFmt)

    fun dateTime(epochMs: Long, zoneId: String = ZoneId.systemDefault().id): String =
        "${date(epochMs, zoneId)} ${time(epochMs, zoneId)}"

    fun isoDate(epochMs: Long, zoneId: String): String = Instant.ofEpochMilli(epochMs).atZone(zone(zoneId)).format(isoDate)
    fun isoTime(epochMs: Long, zoneId: String): String = Instant.ofEpochMilli(epochMs).atZone(zone(zoneId)).format(isoTime)

    /** "exertrack-log-2026-09-14.csv" */
    fun exportFileName(prefix: String, ext: String, epochMs: Long): String =
        "$prefix-${isoDate(epochMs, ZoneId.systemDefault().id)}.$ext"

    /** Safe file-name stem from a workout name. */
    fun fileStem(name: String): String =
        name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "workout" }
}
