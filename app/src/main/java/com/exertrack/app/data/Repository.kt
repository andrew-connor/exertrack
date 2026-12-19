package com.exertrack.app.data

import com.exertrack.app.engine.SessionSnapshot
import com.exertrack.app.engine.SessionStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/**
 * All persisted app data. In-memory StateFlows are the source of truth for the UI; every change
 * is serialised on the calling thread and written to disk on a single background thread, so
 * writes to one file never reorder.
 */
class Repository(private val dir: File) : SessionStore {

    companion object {
        const val MAX_ROUNDS = 99
        const val MAX_LEAD_IN_SEC = 60
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")

        private fun sha1(text: String): String =
            MessageDigest.getInstance("SHA-1").digest(text.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private val workoutsFile = File(dir, "workouts.json")
    private val logFile = File(dir, "log.json")
    private val settingsFile = File(dir, "settings.json")
    private val sessionFile = File(dir, "session.json")
    /** One `<sessionId>.json` per logged session: its timeline and exercise notes (see [SessionDetails]). */
    private val detailsDir = File(dir, "details")
    /** Photos and videos attached to exercises; see [MediaFiles]. */
    val mediaDir = File(dir, "media")

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "exertrack-io").apply { isDaemon = true } }

    private val _workouts = MutableStateFlow<List<Workout>>(emptyList())
    val workouts: StateFlow<List<Workout>> = _workouts.asStateFlow()

    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    /** Newest first. */
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    @Volatile private var snapshot: SessionSnapshot? = null

    private val _details = MutableStateFlow<Map<String, SessionDetails>>(emptyMap())
    /**
     * Session details read or written in this process, by session id. Details are loaded on
     * demand with [findDetails]; a session missing here may still have a file on disk.
     */
    val details: StateFlow<Map<String, SessionDetails>> = _details.asStateFlow()

    /** Sessions whose details were deleted in this process, so a late read cannot bring them back. */
    private val deletedDetails: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Sessions whose unreadable details file has already been copied aside in this process. */
    private val copiedDetails: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Copies kept of data files that could not be read in full (names inside the app's files directory). */
    @Volatile var unreadableCopies: List<String> = emptyList()
        private set

    /** Read everything from disk. Call once at startup before anything else. Seeds the sample workout on first launch. */
    fun load(now: Long = System.currentTimeMillis()) {
        dir.mkdirs()
        // A file that cannot be read in full is copied aside before anything is written over it,
        // so no history is ever lost to a damaged or unexpected file.
        val settingsText = readText(settingsFile)
        val settingsParsed = settingsText?.let { runCatching { Json.parseSettingsDocument(it) }.getOrNull() }
        if (settingsText != null && settingsParsed == null) keepUnreadableCopy(settingsFile, now)
        _settings.value = settingsParsed ?: Settings()

        val logText = readText(logFile)
        val logParsed = logText?.let { runCatching { Json.parseLogFile(it) }.getOrNull() }
        if (logText != null && logParsed?.complete != true) keepUnreadableCopy(logFile, now)
        _log.value = logParsed?.entries?.sortedByDescending { it.startedAt } ?: emptyList()

        val workoutsText = readText(workoutsFile)
        val loaded = workoutsText?.let { runCatching { Json.parseWorkoutsFile(it) }.getOrNull() }
        if (workoutsText != null && loaded?.complete != true) keepUnreadableCopy(workoutsFile, now)
        // Triggers become rests once, in the file too; the file as it was stays beside it.
        if (loaded?.converted == true) keepCopy(workoutsFile, "before-rest-rows", now)
        if (loaded == null) {
            _workouts.value = listOf(SampleWorkout.create(now))
            persistWorkouts()
        } else if (!loaded.manuallyOrdered) {
            // Files from before manual ordering: freeze the order the home screen used to show
            // (most recently used first, then by name) so nothing appears to jump.
            _workouts.value = loaded.workouts.sortedWith(
                compareByDescending<Workout> { it.lastUsedAt ?: Long.MIN_VALUE }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
            )
            persistWorkouts()
        } else {
            _workouts.value = loaded.workouts
            if (loaded.converted) persistWorkouts()
        }
        snapshot = readText(sessionFile)?.let { runCatching { Json.parseSnapshotDocument(it) }.getOrNull() }
        mediaDir.mkdirs()
        // Nothing can still be waiting for a save after a restart, and rows must not point at
        // pending files that will never be committed.
        enqueue { MediaFiles.clearPending(mediaDir) }
        val orphans = _workouts.value.any { w -> w.rows.any { it.media?.isPending == true } }
        if (orphans) {
            _workouts.value = _workouts.value.map { w -> w.copy(rows = w.rows.map { r -> if (r.media?.isPending == true) r.copy(media = null) else r }) }
            persistWorkouts()
        }
        sweepMedia()
    }

    // ---- workouts ----

    fun workout(id: String): Workout? = _workouts.value.firstOrNull { it.id == id }

    /** Insert or replace. Names are trimmed, rows normalised, rounds/lead-in clamped. Returns the stored copy. */
    fun saveWorkout(w: Workout, now: Long = System.currentTimeMillis()): Workout {
        val stored = w.copy(
            name = w.name.trim().ifEmpty { "Untitled workout" },
            rows = w.rows.map { it.normalized() },
            rounds = w.rounds.coerceIn(1, MAX_ROUNDS),
            leadInSec = w.leadInSec.coerceIn(0, MAX_LEAD_IN_SEC),
            updatedAt = now,
        )
        _workouts.update { list ->
            if (list.any { it.id == stored.id }) list.map { if (it.id == stored.id) stored else it } else list + stored
        }
        persistWorkouts()
        sweepMedia()
        return stored
    }

    fun deleteWorkout(id: String) = deleteWorkouts(setOf(id))

    /** Delete every workout in [ids] with a single write. Their log entries stay. */
    fun deleteWorkouts(ids: Set<String>) {
        _workouts.update { list -> list.filterNot { it.id in ids } }
        persistWorkouts()
        sweepMedia()
    }

    /**
     * Delete media files (and previews) that no exercise references any more. Runs on the
     * writer thread after the current writes, so it never races a save. Pending picks are left
     * alone: they are committed or discarded by the row editor.
     */
    fun sweepMedia() {
        val referenced = HashSet<String>()
        for (w in _workouts.value) for (r in w.rows) r.media?.let { referenced += it.file; referenced += it.thumbFile }
        enqueue { MediaFiles.sweep(mediaDir, referenced) }
    }

    /** Every media file the workouts reference, for backups. */
    fun referencedMedia(): List<RowMedia> =
        _workouts.value.flatMap { w -> w.rows.mapNotNull { it.media } }.filterNot { it.isPending }

    /**
     * Put the workout [fromId] where [toId] currently sits (the list order is the home screen
     * order). Everything in between shifts by one. Unknown ids are ignored.
     */
    fun moveWorkout(fromId: String, toId: String) {
        if (fromId == toId) return
        _workouts.update { list ->
            val from = list.indexOfFirst { it.id == fromId }
            val to = list.indexOfFirst { it.id == toId }
            if (from < 0 || to < 0) return@update list
            list.toMutableList().apply { add(to, removeAt(from)) }
        }
        persistWorkouts()
    }

    fun renameWorkout(id: String, name: String, now: Long = System.currentTimeMillis()) {
        val w = workout(id) ?: return
        saveWorkout(w.copy(name = name), now)
    }

    /**
     * Copy a workout (new ids for it and its rows) under a unique "name (2)" style name.
     * [copyMedia] duplicates an attached photo or video so the two workouts never share a file;
     * it returns null when the copy fails, in which case the new row has no media.
     */
    fun duplicateWorkout(
        id: String,
        now: Long = System.currentTimeMillis(),
        copyMedia: (RowMedia) -> RowMedia? = { null },
    ): Workout? {
        val w = workout(id) ?: return null
        val copy = w.copy(
            id = newId(),
            name = uniqueName(w.name),
            rows = w.rows.map { it.copy(id = newId(), media = it.media?.let(copyMedia)) },
            createdAt = now,
            updatedAt = now,
            lastUsedAt = null,
        )
        val saved = saveWorkout(copy, now)
        // The list order is the user's order: a copy belongs right under its original.
        _workouts.update { list ->
            val original = list.indexOfFirst { it.id == id }
            val added = list.indexOfFirst { it.id == saved.id }
            if (original < 0 || added < 0) list
            else list.toMutableList().apply { add(original + 1, removeAt(added)) }
        }
        persistWorkouts()
        return saved
    }

    /** "name", or "name (2)", "name (3)" ... whichever is not taken (case-insensitive). */
    fun uniqueName(base: String): String {
        val trimmed = base.trim().ifEmpty { "Untitled workout" }
        val taken = _workouts.value.map { it.name.lowercase() }.toSet()
        if (trimmed.lowercase() !in taken) return trimmed
        val stem = Regex("""^(.*?)\s\((\d+)\)$""").find(trimmed)?.groupValues?.get(1) ?: trimmed
        var n = 2
        while ("${stem.lowercase()} ($n)" in taken) n++
        return "$stem ($n)"
    }

    fun newWorkout(name: String = "New workout", now: Long = System.currentTimeMillis()): Workout =
        saveWorkout(Workout(name = uniqueName(name), rows = emptyList(), createdAt = now, updatedAt = now), now)

    // ---- settings ----

    fun updateSettings(transform: (Settings) -> Settings) {
        _settings.update(transform)
        val text = Json.settingsDocument(_settings.value)
        enqueue { writeAtomic(settingsFile, text) }
    }

    // ---- log ----

    fun updateLogNotes(id: String, notes: String) {
        _log.update { list -> list.map { if (it.id == id) it.copy(notes = notes) else it } }
        persistLog()
    }

    fun deleteLogEntry(id: String) = deleteLog(id)

    override fun upsertLog(entry: LogEntry) {
        _log.update { list ->
            val without = list.filterNot { it.id == entry.id }
            (without + entry).sortedByDescending { it.startedAt }
        }
        persistLog()
    }

    override fun deleteLog(entryId: String) {
        _log.update { list -> list.filterNot { it.id == entryId } }
        persistLog()
        deleteDetails(entryId)
    }

    override fun findLog(entryId: String): LogEntry? = _log.value.firstOrNull { it.id == entryId }

    // ---- session details ----

    /**
     * The session's details, from memory or else from its file (which is then kept in memory).
     * Safe to call from any thread; reading a file is quick but best done off the main thread.
     */
    override fun findDetails(sessionId: String): SessionDetails? {
        _details.value[sessionId]?.let { return it }
        val loaded = readDetailsFile(sessionId) ?: return null
        _details.update { map -> if (sessionId in map || sessionId in deletedDetails) map else map + (sessionId to loaded) }
        return _details.value[sessionId]
    }

    /** Like [findDetails] but without keeping a file's contents in memory (exports and backups of many sessions). */
    fun readDetails(sessionId: String): SessionDetails? = _details.value[sessionId] ?: readDetailsFile(sessionId)

    override fun saveTimeline(sessionId: String, segments: List<Segment>, savedAt: Long) {
        val base = findDetails(sessionId)
        deletedDetails.remove(sessionId)
        val updated = _details.updateAndGet { map ->
            val current = map[sessionId] ?: base ?: SessionDetails(sessionId)
            map + (sessionId to current.copy(segments = segments, savedAt = savedAt))
        }
        persistDetails(updated.getValue(sessionId))
    }

    /** Set (or with blank [text], remove) the session note on one exercise in one round. */
    fun updateStepNote(sessionId: String, ref: StepRef, text: String, now: Long = System.currentTimeMillis()) {
        val base = findDetails(sessionId)
        deletedDetails.remove(sessionId)
        val trimmed = text.trim()
        val updated = _details.updateAndGet { map ->
            val current = map[sessionId] ?: base ?: SessionDetails(sessionId)
            val others = current.notes.filterNot { it.ref.key == ref.key }
            val notes = if (trimmed.isEmpty()) others else others + StepNote(ref, trimmed, now)
            map + (sessionId to current.copy(notes = notes))
        }
        persistDetails(updated.getValue(sessionId))
    }

    private fun deleteDetails(sessionId: String) {
        deletedDetails.add(sessionId)
        _details.update { it - sessionId }
        val file = detailsFile(sessionId)
        enqueue { file.delete() }
    }

    private fun persistDetails(d: SessionDetails) {
        val text = Json.detailsDocument(d)
        val file = detailsFile(d.sessionId)
        enqueue { writeAtomic(file, text) }
    }

    private fun readDetailsFile(sessionId: String): SessionDetails? {
        if (sessionId in deletedDetails) return null
        val file = detailsFile(sessionId)
        val text = readText(file) ?: return null
        val parsed = runCatching { Json.parseDetailsDocument(text) }.getOrNull()
        if (parsed == null) {
            // Never let a later save replace a file that could not be read: copy it aside once.
            if (copiedDetails.add(sessionId)) enqueue { keepUnreadableCopy(file, System.currentTimeMillis()) }
            return null
        }
        return parsed.copy(sessionId = sessionId)
    }

    /** Session ids are UUIDs; anything else (say, from a hand-edited backup) is hashed into a safe file name. */
    private fun detailsFile(sessionId: String): File {
        val name = if (SAFE_ID.matches(sessionId)) sessionId else "h" + sha1(sessionId)
        return File(detailsDir, "$name.json")
    }

    override fun touchWorkoutUsed(workoutId: String, at: Long) {
        _workouts.update { list -> list.map { if (it.id == workoutId) it.copy(lastUsedAt = at) else it } }
        persistWorkouts()
    }

    // ---- session snapshot ----

    fun currentSnapshot(): SessionSnapshot? = snapshot

    override fun saveSnapshot(snapshot: SessionSnapshot?) {
        this.snapshot = snapshot
        if (snapshot == null) {
            enqueue { sessionFile.delete() }
        } else {
            val text = Json.snapshotDocument(snapshot)
            enqueue { writeAtomic(sessionFile, text) }
        }
    }

    // ---- backup ----

    /**
     * Replace all data (restore from backup). A backup written before manual ordering existed
     * ([manuallyOrdered] false) is put in the order its home screen used to show, most recently
     * used first, instead of its file order.
     */
    fun replaceAll(
        workouts: List<Workout>,
        log: List<LogEntry>,
        settings: Settings,
        manuallyOrdered: Boolean = true,
        details: List<SessionDetails> = emptyList(),
    ) {
        val ordered = if (manuallyOrdered) workouts else workouts.sortedWith(
            compareByDescending<Workout> { it.lastUsedAt ?: Long.MIN_VALUE }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
        )
        _workouts.value = ordered.map { w -> w.copy(rows = w.rows.map { it.normalized() }) }
        _log.value = log.sortedByDescending { it.startedAt }
        _settings.value = settings
        persistWorkouts()
        persistLog()
        val text = Json.settingsDocument(settings)
        enqueue { writeAtomic(settingsFile, text) }
        replaceDetails(log.map { it.id }.toSet(), details)
        sweepMedia()
    }

    /**
     * After a restore: write the backup's session details, keep the details already on this
     * phone for restored sessions the backup has none for (backups from before timelines), and
     * delete details of sessions that are no longer in the log.
     */
    private fun replaceDetails(logIds: Set<String>, incoming: List<SessionDetails>) {
        val provided = incoming.filter { it.sessionId in logIds }.associateBy { it.sessionId }
        deletedDetails.removeAll(logIds)
        // Details not in memory stay in their files and load on demand.
        _details.update { map -> map.filterKeys { it in logIds && it !in provided } + provided }
        provided.values.forEach { persistDetails(it) }
        val keepNames = logIds.map { detailsFile(it).name }.toSet()
        enqueue {
            detailsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json") && !f.name.contains(".unreadable-") && f.name !in keepNames) f.delete()
            }
        }
    }

    /** Block until every queued write has completed (tests, and before sharing a backup). */
    fun flush() {
        writer.submit { }.get()
    }

    // ---- disk ----

    private fun persistWorkouts() {
        val text = Json.workoutsDocument(_workouts.value)
        enqueue { writeAtomic(workoutsFile, text) }
    }

    private fun persistLog() {
        val text = Json.logDocument(_log.value)
        enqueue { writeAtomic(logFile, text) }
    }

    private fun enqueue(block: () -> Unit) {
        writer.execute {
            try { block() } catch (e: Exception) { android.util.Log.e("Exertrack", "write failed", e) }
        }
    }

    private fun keepUnreadableCopy(file: File, now: Long) {
        val copy = keepCopy(file, "unreadable", now) ?: return
        unreadableCopies = unreadableCopies + copy
        runCatching { android.util.Log.w("Exertrack", "could not read all of ${file.name}; kept a copy as $copy") }
    }

    /** Copy [file] to `<name>.<reason>-<time>.<ext>` beside it. Returns the copy's name, or null when it failed. */
    private fun keepCopy(file: File, reason: String, now: Long): String? = runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val copy = File(file.parentFile, "${file.nameWithoutExtension}.$reason-$stamp.${file.extension}")
        Files.copy(file.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
        copy.name
    }.getOrNull()

    private fun readText(file: File): String? =
        if (file.isFile) runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() else null

    private fun writeAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, StandardCharsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

object SampleWorkout {
    fun create(now: Long): Workout = Workout(
        name = "Sample circuit",
        rounds = 2,
        leadInSec = 3,
        createdAt = now,
        updatedAt = now,
        rows = listOf(
            WorkoutRow(name = "Jumping jacks", durationSec = 40, notes = "Warm-up pace"),
            WorkoutRow.rest(15),
            WorkoutRow(name = "Push-ups", notes = "10 reps, tap Done when finished"),
            WorkoutRow.rest(null),
            WorkoutRow(name = "Squats", durationSec = 45),
            WorkoutRow.rest(15),
            WorkoutRow(name = "Plank", durationSec = 30, notes = "Keep hips level"),
            WorkoutRow.rest(20),
            WorkoutRow(name = "Lunges", durationSec = 45, notes = "Alternate legs"),
            WorkoutRow(name = "Mountain climbers", durationSec = 30),
            WorkoutRow.rest(20),
            WorkoutRow(name = "Glute bridge", durationSec = 40),
            WorkoutRow.rest(60),
        ),
    )
}
