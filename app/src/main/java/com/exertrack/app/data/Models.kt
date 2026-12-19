package com.exertrack.app.data

import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

enum class MediaKind { IMAGE, VIDEO }

/**
 * A photo or video attached to an exercise, stored as a file in the app's private media
 * directory (see data/MediaFiles.kt). [file] is the name relative to that directory, e.g.
 * "3f2a...c1.jpg"; a still-pending pick lives under "pending/" until the row is saved.
 */
data class RowMedia(val file: String, val kind: MediaKind) {
    /** The small JPEG preview generated when the media was imported, next to [file]. */
    val thumbFile: String get() = file.substringBeforeLast('.') + ".thumb.jpg"
    val isPending: Boolean get() = file.startsWith("pending/")
}

/**
 * One row of a workout: an exercise, or a rest. Rows run in list order, each one rolling straight
 * into the next.
 */
data class WorkoutRow(
    val id: String = newId(),
    val name: String,
    /** Seconds; null = open-ended: it counts up until the user taps (Done for an exercise, Start next for a rest). Never 0. */
    val durationSec: Int? = null,
    val notes: String = "",
    /** Optional photo or video shown while the exercise is coming up or running. */
    val media: RowMedia? = null,
    /** A rest rather than an exercise: always named [REST_NAME], never numbered or counted. */
    val isRest: Boolean = false,
) {
    val isUntimed: Boolean get() = durationSec == null || durationSec <= 0

    /**
     * Trims the name, turns a 0 or negative duration into null so the rest of the app can rely on
     * null == untimed, and makes any row named "Rest" a rest, so the name means the same in a
     * spreadsheet and in the app. (With a photo or video attached it stays an exercise: a rest
     * has nowhere to show it.)
     */
    fun normalized(): WorkoutRow {
        val rest = isRest || (media == null && isRestName(name))
        return copy(
            name = if (rest) REST_NAME else name.trim(),
            durationSec = durationSec?.takeIf { it > 0 },
            isRest = rest,
        )
    }

    companion object {
        const val REST_NAME = "Rest"

        /** True for the one name that means a rest: "Rest", in any case ("Rest-pause curls" is an exercise). */
        fun isRestName(name: String): Boolean = name.trim().equals(REST_NAME, ignoreCase = true)

        fun rest(durationSec: Int?, notes: String = "", id: String = newId()): WorkoutRow =
            WorkoutRow(id = id, name = REST_NAME, durationSec = durationSec, notes = notes, isRest = true)
    }
}

data class Workout(
    val id: String = newId(),
    val name: String,
    val rows: List<WorkoutRow>,
    /** How many times the whole row list is performed. Always >= 1. */
    val rounds: Int = 1,
    /** "Get ready" countdown before the exercise a session starts at or jumps to. 0 disables. */
    val leadInSec: Int = 3,
    /** Free text about the workout as a whole (shown before starting and from the timer's menu). */
    val notes: String = "",
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long? = null,
    /** content:// URI of the spreadsheet this workout was imported from, if any. */
    val sourceUri: String? = null,
    /** Sheet name inside that spreadsheet (null for CSV). */
    val sourceSheet: String? = null,
) {
    /** Exercises in the list; rests are not counted. */
    val exerciseCount: Int get() = rows.count { !it.isRest }

    /** Exercises over all rounds: what the log counts as completed out of. */
    val totalExercises: Int get() = exerciseCount * rounds

    /**
     * How many steps, (round, row) pairs, a session runs: every row in every round except rests at
     * the very end, which nothing follows. A rest at the end of the list therefore runs between
     * rounds only. 0 when there is no exercise.
     */
    val totalSteps: Int get() = if (exerciseCount == 0) 0 else rows.size * rounds - rows.takeLastWhile { it.isRest }.size

    /** 1-based position of the row at [rowIndex] among the exercises; 0 for a rest. */
    fun exerciseNumber(rowIndex: Int): Int =
        if (rowIndex !in rows.indices || rows[rowIndex].isRest) 0 else rows.take(rowIndex + 1).count { !it.isRest }

    /** The first exercise at or after [step]: the step itself, or the exercise a rest leads into. Null when there is none. */
    fun exerciseStepFrom(step: Int): Int? = (step.coerceAtLeast(0) until totalSteps).firstOrNull { !rows[it % rows.size].isRest }

    /**
     * Sum of the timed exercises and rests a session runs. Untimed rows contribute nothing. Used
     * for the "~24 min" estimate on the home screen.
     */
    fun estimatedSeconds(): Int {
        if (totalSteps == 0) return 0
        val lastRests = rows.takeLastWhile { it.isRest }.sumOf { it.durationSec ?: 0 }
        return rows.sumOf { it.durationSec ?: 0 } * rounds - lastRests
    }
}

enum class SessionStatus { IN_PROGRESS, COMPLETED, STOPPED, INTERRUPTED }

/** One row of the workout log: a single session of a workout. */
data class LogEntry(
    val id: String = newId(),
    val workoutId: String,
    /** Snapshot of the workout name when the session ran. */
    val workoutName: String,
    /** Epoch milliseconds. */
    val startedAt: Long,
    /** Epoch milliseconds; null while IN_PROGRESS. */
    val finishedAt: Long? = null,
    /** IANA zone id the session was recorded in, e.g. "America/Chicago". */
    val zoneId: String,
    /** Wall-clock seconds from start to finish, including pauses. */
    val elapsedSec: Int = 0,
    val pausedSec: Int = 0,
    /** Exercises completed, over all rounds. Rests are never counted here or in the next two. */
    val completedSteps: Int = 0,
    val totalSteps: Int,
    val rounds: Int,
    val rowCount: Int,
    val status: SessionStatus = SessionStatus.IN_PROGRESS,
    val notes: String = "",
)

// ---- session details: the timeline and the per-exercise notes of one session ----

/** What a stretch of a session's timeline was. [label] is the text shown in the app and the exports. */
enum class SegmentKind(val label: String) {
    LEAD_IN("Get ready"),
    ANNOUNCE("Announcement"),
    EXERCISE("Exercise"),
    REST("Rest"),
    /** Waiting for a tap between exercises. Only in older sessions; an untimed rest does this now. */
    WAIT("Waiting"),
    PAUSE("Paused"),
    /** The app was closed (or killed) mid-session; runs from the last save until the session was resumed. */
    APP_CLOSED("App closed"),
}

/** Why a timeline segment ended. [label] is the text shown in the app and the exports. */
enum class SegmentEnd(val label: String) {
    TIMER("Time up"),
    DONE("Done"),
    SKIP("Skipped"),
    BACK("Back"),
    JUMP("Start from here"),
    /** The big button: end an untimed rest, or cut an announcement short. */
    TAP("Tapped"),
    SPOKEN("Finished speaking"),
    TIMEOUT("Speech timed out"),
    PAUSED("Paused"),
    RESUMED("Resumed"),
    EDITED("Workout edited"),
    ENDED("Ended workout"),
    APP_CLOSED("App closed"),
    REOPENED("Reopened"),
}

/** One (round, row) of a session, with the row's name and position when it ran. */
data class StepRef(
    /** 1-based. */
    val round: Int,
    val rowId: String,
    val rowName: String,
    /** 1-based position among the workout's exercises; 0 for a rest. */
    val rowNumber: Int,
) {
    val key: StepKey get() = StepKey(round, rowId)
    val isRest: Boolean get() = rowNumber <= 0
}

/** Identifies one row in one round, stable even if the workout's rows are reordered mid-session. */
data class StepKey(val round: Int, val rowId: String)

/** One stretch of a session: a get-ready countdown, an announcement, an exercise, a rest or a pause. */
data class Segment(
    val kind: SegmentKind,
    /**
     * 0-based step the stretch belongs to: the row running, announced, paused or about to start.
     * In sessions from before rests were rows, a rest or wait belongs to the exercise it leads into.
     */
    val step: Int,
    val ref: StepRef,
    /** Epoch ms. */
    val startedAt: Long,
    /** Epoch ms; null while the segment is still open. */
    val endedAt: Long?,
    /** Planned length of a countdown (get ready, timed exercise, rest); null for count-up phases and pauses. */
    val plannedMs: Long?,
    /** How long the segment ran with pauses left out. For a pause, how long the pause lasted. */
    val activeMs: Long,
    /** Time spent paused while this segment was open. */
    val pausedMs: Long = 0,
    /** Null while the segment is still open. */
    val endedBy: SegmentEnd?,
)

/** The user's note on one exercise in one round of a session, separate from the exercise's planning notes. */
data class StepNote(
    val ref: StepRef,
    val text: String,
    /** Epoch ms. */
    val updatedAt: Long,
)

/**
 * Step-by-step record of one session, stored beside the log (one file per session) so the log
 * itself stays small. Sessions logged before timelines existed have no details.
 */
data class SessionDetails(
    val sessionId: String,
    /** In start order. */
    val segments: List<Segment> = emptyList(),
    val notes: List<StepNote> = emptyList(),
    /** Epoch ms of the last write of [segments]; open segments were current as of this time. */
    val savedAt: Long = 0,
) {
    fun note(key: StepKey): StepNote? = notes.firstOrNull { it.ref.key == key }

    /**
     * Every (round, exercise) that ran in this session, plus any that only has a note, in
     * workout order (round, then position). Used for the exercise-notes lists.
     */
    fun exerciseSteps(): List<StepRef> {
        val byKey = LinkedHashMap<StepKey, StepRef>()
        for (s in segments) if (s.kind == SegmentKind.EXERCISE) byKey.putIfAbsent(s.ref.key, s.ref)
        for (n in notes) byKey.putIfAbsent(n.ref.key, n.ref)
        return byKey.values.sortedWith(compareBy<StepRef> { it.round }.thenBy { it.rowNumber })
    }
}

enum class VibrationMode { ALWAYS, WHEN_SILENT, NEVER }

data class Settings(
    val speechEnabled: Boolean = true,
    val duckOtherAudio: Boolean = true,
    val vibrationMode: VibrationMode = VibrationMode.WHEN_SILENT,
    val chimesMuted: Boolean = false,
    val keepScreenOn: Boolean = true,
    val warningTicks: Boolean = true,
)
