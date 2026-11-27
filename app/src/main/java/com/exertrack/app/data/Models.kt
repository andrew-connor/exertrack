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

/** One exercise in a workout table. */
data class ExerciseRow(
    val id: String = newId(),
    val name: String,
    /** Seconds; null = untimed (the exercise ends when the user taps Done). */
    val durationSec: Int? = null,
    /** Seconds of automatic rest before the next exercise; null = manual trigger (wait for a tap). Never 0. */
    val triggerSec: Int? = null,
    val notes: String = "",
    /** Optional photo or video shown while the exercise is pending or running. */
    val media: RowMedia? = null,
) {
    val isUntimed: Boolean get() = durationSec == null || durationSec <= 0
    val isManual: Boolean get() = triggerSec == null || triggerSec <= 0

    /** Normalises 0 / negative values to null so the rest of the app can rely on null == untimed/manual. */
    fun normalized(): ExerciseRow = copy(
        name = name.trim(),
        durationSec = durationSec?.takeIf { it > 0 },
        triggerSec = triggerSec?.takeIf { it > 0 },
    )
}

data class Workout(
    val id: String = newId(),
    val name: String,
    val rows: List<ExerciseRow>,
    /** How many times the whole row list is performed. Always >= 1. */
    val rounds: Int = 1,
    /** "Get ready" countdown after Start and after each manual advance. 0 disables. */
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
    val totalSteps: Int get() = rows.size * rounds

    /**
     * Sum of timed durations and automatic rests over all rounds. Manual waits and untimed
     * rows contribute nothing. Used for the "~24 min" estimate on the home screen.
     */
    fun estimatedSeconds(): Int {
        if (rows.isEmpty()) return 0
        var perRound = 0
        rows.forEachIndexed { i, row ->
            perRound += row.durationSec ?: 0
            // the last row's trigger only applies between rounds, never after the final step
            perRound += row.triggerSec ?: 0
        }
        val total = perRound * rounds - (rows.last().triggerSec ?: 0)
        return maxOf(0, total)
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
    /** The big button: start the next exercise from a wait, or cut an announcement short. */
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

/** One (round, exercise) of a session, with the exercise's name and position when it ran. */
data class StepRef(
    /** 1-based. */
    val round: Int,
    val rowId: String,
    val rowName: String,
    /** 1-based position of the exercise in the workout. */
    val rowNumber: Int,
) {
    val key: StepKey get() = StepKey(round, rowId)
}

/** Identifies one exercise in one round, stable even if the workout's rows are reordered mid-session. */
data class StepKey(val round: Int, val rowId: String)

/** One stretch of a session: a get-ready countdown, an announcement, an exercise, a rest, a wait or a pause. */
data class Segment(
    val kind: SegmentKind,
    /** 0-based step. Rests, waits, get-readys and announcements belong to the step they lead into. */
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
