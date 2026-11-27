package com.exertrack.app.engine

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SessionDetails

enum class ChimeKind { DONE, GO, TICK, COMPLETE }

/** Sounds, vibration and speech. Implemented by audio/AudioCues.kt; faked in engine tests. */
interface Cues {
    fun chime(kind: ChimeKind)
    /**
     * Speak [text]; when [interrupt] is true anything queued or in progress is dropped first.
     * [onDone] must be invoked exactly once, on the calling thread, when the utterance has
     * finished, failed, been interrupted, or could not be spoken at all (speech muted, engine
     * unavailable, blank text). The engine uses it to hold a countdown until its announcement ends.
     */
    fun speak(text: String, interrupt: Boolean = false, onDone: (() -> Unit)? = null)
    fun stopSpeaking()
    /** Called when a session starts so the speech engine can be warmed up. */
    fun prepare() {}
}

/** Persistence hooks the engine needs. Implemented by data/Repository.kt; faked in tests. */
interface SessionStore {
    /** Write (or clear with null) the resumable snapshot. */
    fun saveSnapshot(snapshot: SessionSnapshot?)
    /** Insert or update the log entry with the same id. */
    fun upsertLog(entry: LogEntry)
    /** Delete the log entry and its session details. */
    fun deleteLog(entryId: String)
    fun findLog(entryId: String): LogEntry?
    /** The session's timeline and exercise notes, or null when it has none. */
    fun findDetails(sessionId: String): SessionDetails?
    /**
     * Replace the session's timeline with [segments], keeping its exercise notes (the notes are
     * written by the UI through the store, never by the engine). [savedAt] is the wall time the
     * open segments in [segments] are current as of.
     */
    fun saveTimeline(sessionId: String, segments: List<Segment>, savedAt: Long)
    /** Record that a workout was started. */
    fun touchWorkoutUsed(workoutId: String, at: Long)
}
