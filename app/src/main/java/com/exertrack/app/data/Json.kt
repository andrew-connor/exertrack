package com.exertrack.app.data

import com.exertrack.app.engine.Phase
import com.exertrack.app.engine.SessionSnapshot
import org.json.JSONArray
import org.json.JSONObject

/** JSON (de)serialisation for every persisted type, using the platform org.json. */
object Json {
    const val SCHEMA_VERSION = 1

    /**
     * Marks a document whose rests are rows of their own. In older ones each exercise carried a
     * "trigger" for the next one instead, which is turned into rows while reading (see [Triggers]).
     */
    const val REST_ROWS_VERSION = 1

    fun hasRestRows(o: JSONObject): Boolean = o.optInt("restRowsVersion", 0) >= REST_ROWS_VERSION

    // ---- rows / workouts ----

    fun row(r: WorkoutRow): JSONObject = JSONObject()
        .put("id", r.id)
        .put("name", r.name)
        .put("rest", r.isRest)
        .put("durationSec", r.durationSec ?: JSONObject.NULL)
        .put("notes", r.notes)
        .put("media", r.media?.let { media(it) } ?: JSONObject.NULL)

    fun row(o: JSONObject): WorkoutRow = WorkoutRow(
        id = o.optString("id").ifEmpty { newId() },
        name = o.optString("name"),
        durationSec = intOrNull(o, "durationSec"),
        notes = o.optString("notes"),
        media = o.optJSONObject("media")?.let { media(it) },
        isRest = o.optBoolean("rest", false),
    ).normalized()

    fun media(m: RowMedia): JSONObject = JSONObject()
        .put("file", m.file)
        .put("kind", m.kind.name)

    /** Null when the entry is unusable (no file name or unknown kind). */
    fun media(o: JSONObject): RowMedia? {
        val file = o.optString("file").takeIf { it.isNotBlank() } ?: return null
        val kind = runCatching { MediaKind.valueOf(o.optString("kind")) }.getOrNull() ?: return null
        return RowMedia(file, kind)
    }

    fun workout(w: Workout): JSONObject = JSONObject()
        .put("id", w.id)
        .put("name", w.name)
        .put("rows", JSONArray().apply { w.rows.forEach { put(row(it)) } })
        .put("rounds", w.rounds)
        .put("leadInSec", w.leadInSec)
        .put("notes", w.notes)
        .put("createdAt", w.createdAt)
        .put("updatedAt", w.updatedAt)
        .put("lastUsedAt", w.lastUsedAt ?: JSONObject.NULL)
        .put("sourceUri", w.sourceUri ?: JSONObject.NULL)
        .put("sourceSheet", w.sourceSheet ?: JSONObject.NULL)

    /** [restRows] is false for a workout out of a document from before rests were rows ([hasRestRows]). */
    fun workout(o: JSONObject, restRows: Boolean = true): Workout {
        val rounds = o.optInt("rounds", 1).coerceIn(1, Repository.MAX_ROUNDS)
        val items = o.optJSONArray("rows")?.let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } } ?: emptyList()
        return Workout(
            id = o.optString("id").ifEmpty { newId() },
            name = o.optString("name").ifEmpty { "Untitled workout" },
            rows = if (restRows) {
                items.map { row(it) }
            } else {
                Triggers.toRows(items.map { row(it) to Triggers.restFor(intOrNull(it, "triggerSec")) }, rounds)
            },
            rounds = rounds,
            leadInSec = o.optInt("leadInSec", 3).coerceIn(0, Repository.MAX_LEAD_IN_SEC),
            notes = o.optString("notes"),
            createdAt = o.optLong("createdAt", 0L),
            updatedAt = o.optLong("updatedAt", 0L),
            lastUsedAt = longOrNull(o, "lastUsedAt"),
            sourceUri = stringOrNull(o, "sourceUri"),
            sourceSheet = stringOrNull(o, "sourceSheet"),
        )
    }

    /** Marks a workouts document whose list order is the user's chosen order (older files were sorted on display). */
    const val MANUAL_ORDER_VERSION = 1

    fun workoutsDocument(list: List<Workout>): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("orderVersion", MANUAL_ORDER_VERSION)
        .put("restRowsVersion", REST_ROWS_VERSION)
        .put("workouts", JSONArray().apply { list.forEach { put(workout(it)) } })
        .toString(2)

    fun parseWorkoutsDocument(text: String): List<Workout> = parseWorkoutsFile(text).workouts

    /**
     * [complete] is false when part of the file could not be read, and [converted] is true when its
     * triggers were turned into rests just now. Either way the caller keeps a copy of the file.
     */
    data class WorkoutsFile(
        val workouts: List<Workout>,
        val manuallyOrdered: Boolean,
        val complete: Boolean = true,
        val converted: Boolean = false,
    )

    fun parseWorkoutsFile(text: String): WorkoutsFile {
        val o = JSONObject(text)
        val arr = o.optJSONArray("workouts")
        val restRows = hasRestRows(o)
        val workouts = objects(arr).map { workout(it, restRows) }
        return WorkoutsFile(
            workouts,
            manuallyOrdered = o.optInt("orderVersion", 0) >= MANUAL_ORDER_VERSION,
            complete = arr != null && workouts.size == arr.length(),
            converted = !restRows,
        )
    }

    // ---- log ----

    fun logEntry(e: LogEntry): JSONObject = JSONObject()
        .put("id", e.id)
        .put("workoutId", e.workoutId)
        .put("workoutName", e.workoutName)
        .put("startedAt", e.startedAt)
        .put("finishedAt", e.finishedAt ?: JSONObject.NULL)
        .put("zoneId", e.zoneId)
        .put("elapsedSec", e.elapsedSec)
        .put("pausedSec", e.pausedSec)
        .put("completedSteps", e.completedSteps)
        .put("totalSteps", e.totalSteps)
        .put("rounds", e.rounds)
        .put("rowCount", e.rowCount)
        .put("status", e.status.name)
        .put("notes", e.notes)

    fun logEntry(o: JSONObject): LogEntry = LogEntry(
        id = o.optString("id").ifEmpty { newId() },
        workoutId = o.optString("workoutId"),
        workoutName = o.optString("workoutName"),
        startedAt = o.optLong("startedAt", 0L),
        finishedAt = longOrNull(o, "finishedAt"),
        zoneId = o.optString("zoneId").ifEmpty { "UTC" },
        elapsedSec = o.optInt("elapsedSec", 0),
        pausedSec = o.optInt("pausedSec", 0),
        completedSteps = o.optInt("completedSteps", 0),
        totalSteps = o.optInt("totalSteps", 0),
        rounds = o.optInt("rounds", 1),
        rowCount = o.optInt("rowCount", 0),
        status = runCatching { SessionStatus.valueOf(o.optString("status")) }.getOrDefault(SessionStatus.INTERRUPTED),
        notes = o.optString("notes"),
    )

    fun logDocument(list: List<LogEntry>): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("entries", JSONArray().apply { list.forEach { put(logEntry(it)) } })
        .toString(2)

    fun parseLogDocument(text: String): List<LogEntry> = parseLogFile(text).entries

    /** [complete] is false when part of the file could not be read (the caller keeps a copy of it). */
    data class LogFile(val entries: List<LogEntry>, val complete: Boolean)

    fun parseLogFile(text: String): LogFile {
        val arr = JSONObject(text).optJSONArray("entries")
        val entries = objects(arr).map { logEntry(it) }
        return LogFile(entries, complete = arr != null && entries.size == arr.length())
    }

    // ---- session details (timeline + exercise notes) ----

    fun stepRef(r: StepRef): JSONObject = JSONObject()
        .put("round", r.round)
        .put("rowId", r.rowId)
        .put("rowName", r.rowName)
        .put("rowNumber", r.rowNumber)

    fun stepRef(o: JSONObject): StepRef = StepRef(
        round = o.optInt("round", 1),
        rowId = o.optString("rowId"),
        rowName = o.optString("rowName"),
        rowNumber = o.optInt("rowNumber", 0),
    )

    fun segment(s: Segment): JSONObject = JSONObject()
        .put("kind", s.kind.name)
        .put("step", s.step)
        .put("ref", stepRef(s.ref))
        .put("startedAt", s.startedAt)
        .put("endedAt", s.endedAt ?: JSONObject.NULL)
        .put("plannedMs", s.plannedMs ?: JSONObject.NULL)
        .put("activeMs", s.activeMs)
        .put("pausedMs", s.pausedMs)
        .put("endedBy", s.endedBy?.name ?: JSONObject.NULL)

    /** Null when the entry is unusable (unknown kind or no exercise reference). */
    fun segment(o: JSONObject): Segment? {
        val kind = runCatching { SegmentKind.valueOf(o.optString("kind")) }.getOrNull() ?: return null
        val ref = o.optJSONObject("ref")?.let { stepRef(it) } ?: return null
        return Segment(
            kind = kind,
            step = o.optInt("step", 0),
            ref = ref,
            startedAt = o.optLong("startedAt", 0L),
            endedAt = longOrNull(o, "endedAt"),
            plannedMs = longOrNull(o, "plannedMs"),
            activeMs = o.optLong("activeMs", 0L).coerceAtLeast(0L),
            pausedMs = o.optLong("pausedMs", 0L).coerceAtLeast(0L),
            endedBy = stringOrNull(o, "endedBy")?.let { name -> runCatching { SegmentEnd.valueOf(name) }.getOrNull() },
        )
    }

    fun stepNote(n: StepNote): JSONObject = JSONObject()
        .put("ref", stepRef(n.ref))
        .put("text", n.text)
        .put("updatedAt", n.updatedAt)

    fun stepNote(o: JSONObject): StepNote? {
        val ref = o.optJSONObject("ref")?.let { stepRef(it) } ?: return null
        return StepNote(ref = ref, text = o.optString("text"), updatedAt = o.optLong("updatedAt", 0L))
    }

    fun details(d: SessionDetails): JSONObject = JSONObject()
        .put("sessionId", d.sessionId)
        .put("savedAt", d.savedAt)
        .put("segments", JSONArray().apply { d.segments.forEach { put(segment(it)) } })
        .put("notes", JSONArray().apply { d.notes.forEach { put(stepNote(it)) } })

    /** Entries that cannot be read are dropped one by one; the rest of the document still loads. */
    fun details(o: JSONObject): SessionDetails = SessionDetails(
        sessionId = o.optString("sessionId"),
        savedAt = o.optLong("savedAt", 0L),
        segments = objects(o.optJSONArray("segments")).mapNotNull { segment(it) },
        notes = objects(o.optJSONArray("notes")).mapNotNull { stepNote(it) },
    )

    fun detailsDocument(d: SessionDetails): String =
        details(d).put("schemaVersion", SCHEMA_VERSION).toString()

    fun parseDetailsDocument(text: String): SessionDetails = details(JSONObject(text))

    // ---- settings ----

    fun settings(s: Settings): JSONObject = JSONObject()
        .put("speechEnabled", s.speechEnabled)
        .put("duckOtherAudio", s.duckOtherAudio)
        .put("vibrationMode", s.vibrationMode.name)
        .put("chimesMuted", s.chimesMuted)
        .put("keepScreenOn", s.keepScreenOn)
        .put("warningTicks", s.warningTicks)

    fun settings(o: JSONObject): Settings = Settings(
        speechEnabled = o.optBoolean("speechEnabled", true),
        duckOtherAudio = o.optBoolean("duckOtherAudio", true),
        vibrationMode = runCatching { VibrationMode.valueOf(o.optString("vibrationMode")) }.getOrDefault(VibrationMode.WHEN_SILENT),
        chimesMuted = o.optBoolean("chimesMuted", false),
        keepScreenOn = o.optBoolean("keepScreenOn", true),
        warningTicks = o.optBoolean("warningTicks", true),
    )

    fun settingsDocument(s: Settings): String =
        settings(s).put("schemaVersion", SCHEMA_VERSION).toString(2)

    fun parseSettingsDocument(text: String): Settings = settings(JSONObject(text))

    // ---- session snapshot ----

    fun snapshot(s: SessionSnapshot): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("restRowsVersion", REST_ROWS_VERSION)
        .put("sessionId", s.sessionId)
        .put("workoutId", s.workoutId)
        .put("phase", s.phase.name)
        .put("stepIndex", s.stepIndex)
        .put("remainingMs", s.remainingMs ?: JSONObject.NULL)
        .put("phaseElapsedMs", s.phaseElapsedMs)
        .put("completedSteps", JSONArray(s.completedSteps))
        .put("startedAtWall", s.startedAtWall)
        .put("pausedMs", s.pausedMs)
        .put("savedAtWall", s.savedAtWall)

    fun snapshot(o: JSONObject): SessionSnapshot {
        val steps = o.optJSONArray("completedSteps")?.let { arr -> (0 until arr.length()).map { arr.getInt(it) } } ?: emptyList()
        // A session left over from before rests were rows counted its steps without them, so it
        // cannot be picked up again. As IDLE it is not offered for resuming, only closed in the log.
        val phase = if (hasRestRows(o)) runCatching { Phase.valueOf(o.optString("phase")) }.getOrDefault(Phase.IDLE) else Phase.IDLE
        return SessionSnapshot(
            sessionId = o.getString("sessionId"),
            workoutId = o.getString("workoutId"),
            phase = phase,
            stepIndex = o.optInt("stepIndex", 0),
            remainingMs = longOrNull(o, "remainingMs"),
            phaseElapsedMs = o.optLong("phaseElapsedMs", 0L),
            completedSteps = steps,
            startedAtWall = o.optLong("startedAtWall", 0L),
            pausedMs = o.optLong("pausedMs", 0L),
            savedAtWall = o.optLong("savedAtWall", 0L),
        )
    }

    fun snapshotDocument(s: SessionSnapshot): String = snapshot(s).toString(2)
    fun parseSnapshotDocument(text: String): SessionSnapshot = snapshot(JSONObject(text))

    // ---- helpers ----

    /** The JSON objects in [arr], skipping anything that is not an object. */
    fun objects(arr: JSONArray?): List<JSONObject> =
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }

    fun intOrNull(o: JSONObject, key: String): Int? = if (!o.has(key) || o.isNull(key)) null else o.optInt(key)
    fun longOrNull(o: JSONObject, key: String): Long? = if (!o.has(key) || o.isNull(key)) null else o.optLong(key)
    fun stringOrNull(o: JSONObject, key: String): String? = if (!o.has(key) || o.isNull(key)) null else o.optString(key).takeIf { it.isNotEmpty() }
}
