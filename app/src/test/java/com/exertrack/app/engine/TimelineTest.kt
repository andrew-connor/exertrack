package com.exertrack.app.engine

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentEnd
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.data.Settings
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session timeline the engine records: one segment per stretch, with lengths and how each ended. */
@OptIn(ExperimentalCoroutinesApi::class)
class TimelineTest {

    private class FakeClock(private val scheduler: TestCoroutineScheduler) : Clock {
        val wallBase = 1_800_000_000_000L
        override fun elapsedRealtime(): Long = scheduler.currentTime
        override fun wallTime(): Long = wallBase + scheduler.currentTime
    }

    private class FakeCues : Cues {
        val chimes = mutableListOf<ChimeKind>()
        var autoComplete = true
        private val pendingDone = ArrayDeque<() -> Unit>()
        override fun chime(kind: ChimeKind) { chimes += kind }
        override fun speak(text: String, interrupt: Boolean, onDone: (() -> Unit)?) {
            if (onDone == null) return
            if (autoComplete) onDone() else pendingDone.addLast(onDone)
        }
        fun finishSpeech() { while (pendingDone.isNotEmpty()) pendingDone.removeFirst().invoke() }
        override fun stopSpeaking() { finishSpeech() }
    }

    private class FakeStore : SessionStore {
        var snapshot: SessionSnapshot? = null
        val log = LinkedHashMap<String, LogEntry>()
        val details = LinkedHashMap<String, SessionDetails>()
        override fun saveSnapshot(snapshot: SessionSnapshot?) { this.snapshot = snapshot }
        override fun upsertLog(entry: LogEntry) { log[entry.id] = entry }
        override fun deleteLog(entryId: String) { log.remove(entryId); details.remove(entryId) }
        override fun findLog(entryId: String): LogEntry? = log[entryId]
        override fun touchWorkoutUsed(workoutId: String, at: Long) {}
        override fun findDetails(sessionId: String): SessionDetails? = details[sessionId]
        override fun saveTimeline(sessionId: String, segments: List<Segment>, savedAt: Long) {
            details[sessionId] = (details[sessionId] ?: SessionDetails(sessionId)).copy(segments = segments, savedAt = savedAt)
        }
    }

    private class Harness(scope: TestScope, settings: Settings = Settings()) {
        val clock = FakeClock(scope.testScheduler)
        val cues = FakeCues()
        val store = FakeStore()
        val engine = WorkoutEngine(clock, cues, store, { settings }, scope, { "UTC" })
        val state get() = engine.state.value
        fun segments(): List<Segment> = store.details[state.sessionId ?: store.details.keys.last()]!!.segments
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun workout(rounds: Int = 1, leadIn: Int = 3, rows: List<WorkoutRow> = defaultRows) = Workout(
        id = "w1", name = "Test", rows = rows, rounds = rounds, leadInSec = leadIn, createdAt = 0, updatedAt = 0,
    )

    /** Steps 0 to 4 of a round: an exercise, a timed rest, an untimed exercise, a rest until tapped, an exercise. */
    private val defaultRows = listOf(
        WorkoutRow(id = "a", name = "Push-ups", durationSec = 40),
        WorkoutRow.rest(15, id = "r1"),
        WorkoutRow(id = "b", name = "Plank"),
        WorkoutRow.rest(null, id = "r2"),
        WorkoutRow(id = "c", name = "Squats", durationSec = 10),
    )

    /** kind, ended by, active ms, paused ms, planned ms, step */
    private fun Segment.summary() = listOf(kind, endedBy, activeMs, pausedMs, plannedMs, step)

    private fun WorkoutEngine.stopForTest() {
        if (state.value.isActive) endSession(keepLog = false)
    }

    @Test
    fun `a whole session is recorded stretch by stretch with lengths and causes`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout())
        h.engine.primaryTap() // lead-in for Push-ups, held by its announcement
        val id = h.state.sessionId!!
        assertNull(h.state.noteTarget) // nothing has run yet
        advance(1_500)
        h.cues.finishSpeech()
        advance(3_000) // lead-in runs out -> Push-ups
        assertEquals("a", h.state.noteTarget?.rowId)
        advance(10_000)
        h.engine.pause()
        advance(5_000)
        h.engine.resume()
        advance(30_000) // Push-ups done -> rest, held by its announcement
        assertEquals(Phase.REST, h.state.phase)
        assertEquals("a", h.state.noteTarget?.rowId) // between exercises: the one just finished
        advance(2_000)
        h.cues.finishSpeech()
        advance(15_000) // rest over (not long enough to announce again) -> Plank, untimed
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals("b", h.state.noteTarget?.rowId)
        advance(7_300)
        h.engine.primaryTap() // Done -> rest until tapped
        assertEquals(Phase.REST, h.state.phase)
        advance(4_000)
        h.engine.primaryTap() // start next -> Squats, announced
        assertEquals("b", h.state.noteTarget?.rowId) // Squats has not begun yet
        advance(1_000)
        h.engine.primaryTap() // cuts the announcement short
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals("c", h.state.noteTarget?.rowId)
        advance(10_000) // last exercise ends -> finished
        assertEquals(Phase.FINISHED, h.state.phase)
        assertNull(h.state.noteTarget)

        val segments = h.store.details[id]!!.segments
        assertEquals(
            listOf(
                listOf(SegmentKind.ANNOUNCE, SegmentEnd.SPOKEN, 1_500L, 0L, null, 0),
                listOf(SegmentKind.LEAD_IN, SegmentEnd.TIMER, 3_000L, 0L, 3_000L, 0),
                listOf(SegmentKind.EXERCISE, SegmentEnd.TIMER, 40_000L, 5_000L, 40_000L, 0),
                listOf(SegmentKind.PAUSE, SegmentEnd.RESUMED, 5_000L, 0L, null, 0),
                listOf(SegmentKind.ANNOUNCE, SegmentEnd.SPOKEN, 2_000L, 0L, null, 1),
                listOf(SegmentKind.REST, SegmentEnd.TIMER, 15_000L, 0L, 15_000L, 1),
                listOf(SegmentKind.EXERCISE, SegmentEnd.DONE, 7_300L, 0L, null, 2),
                listOf(SegmentKind.REST, SegmentEnd.TAP, 4_000L, 0L, null, 3),
                listOf(SegmentKind.ANNOUNCE, SegmentEnd.TAP, 1_000L, 0L, null, 4),
                listOf(SegmentKind.EXERCISE, SegmentEnd.TIMER, 10_000L, 0L, 10_000L, 4),
            ),
            segments.map { it.summary() },
        )
        // times of day line up with the session clock and nothing is left open
        val start = h.clock.wallBase
        assertEquals(start, segments.first().startedAt)
        assertEquals(start + 4_500, segments[2].startedAt)
        assertEquals(start + 4_500 + 45_000, segments[2].endedAt)
        assertEquals(start + 14_500, segments[3].startedAt)
        assertTrue(segments.all { it.endedAt != null })
        assertEquals(segments.sortedBy { it.startedAt }, segments)
        // the names and positions are recorded with each segment
        assertEquals(listOf("Push-ups", "Plank", "Squats"), segments.filter { it.kind == SegmentKind.EXERCISE }.map { it.ref.rowName })
        assertEquals(listOf(1, 2, 3), segments.filter { it.kind == SegmentKind.EXERCISE }.map { it.ref.rowNumber })
        // a rest is recorded as a row of its own, without a number
        val rests = segments.filter { it.kind == SegmentKind.REST }.map { it.ref }
        assertEquals(listOf("r1", "r2"), rests.map { it.rowId })
        assertTrue(rests.all { it.isRest && it.rowName == "Rest" && it.rowNumber == 0 })
        assertEquals(SessionStatus.COMPLETED, h.store.log[id]?.status)
    }

    @Test
    fun `back, start from here and ending early are recorded as such`() = runTest {
        val h = Harness(this) // speech completes at once: no announcement lines
        h.engine.load(workout(rounds = 2))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(3_000)
        advance(5_000)
        h.engine.back() // from Push-ups back to its own lead-in
        advance(1_000)
        h.engine.jumpTo(9) // round 2, Squats
        advance(3_000)
        advance(2_000)
        h.engine.endSession(keepLog = true)

        val segments = h.store.details[id]!!.segments
        assertEquals(
            listOf(
                listOf(SegmentKind.LEAD_IN, SegmentEnd.TIMER, 3_000L, 0L, 3_000L, 0),
                listOf(SegmentKind.EXERCISE, SegmentEnd.BACK, 5_000L, 0L, 40_000L, 0),
                listOf(SegmentKind.LEAD_IN, SegmentEnd.JUMP, 1_000L, 0L, 3_000L, 0),
                listOf(SegmentKind.LEAD_IN, SegmentEnd.TIMER, 3_000L, 0L, 3_000L, 9),
                listOf(SegmentKind.EXERCISE, SegmentEnd.ENDED, 2_000L, 0L, 10_000L, 9),
            ),
            segments.map { it.summary() },
        )
        val last = segments.last().ref
        assertEquals(2, last.round)
        assertEquals(3, last.rowNumber)
        assertEquals("c", last.rowId)
    }

    @Test
    fun `discarding a session deletes its timeline with the log entry`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(6_000)
        assertNotNull(h.store.details[id])
        h.engine.endSession(keepLog = false)
        assertNull(h.store.details[id])
    }

    @Test
    fun `a pause during an announcement ends the announcement and the clock starts on resume`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(1_000)
        h.engine.pause()
        advance(3_000)
        h.engine.resume()
        advance(40_000) // Push-ups runs its full 40 s
        h.engine.endSession(keepLog = true)
        val segments = h.store.details[id]!!.segments
        assertEquals(
            listOf(
                listOf(SegmentKind.ANNOUNCE, SegmentEnd.PAUSED, 1_000L, 0L, null, 0),
                listOf(SegmentKind.PAUSE, SegmentEnd.RESUMED, 3_000L, 0L, null, 0),
                listOf(SegmentKind.EXERCISE, SegmentEnd.TIMER, 40_000L, 0L, 40_000L, 0),
            ),
            segments.take(3).map { it.summary() },
        )
    }

    @Test
    fun `skipping while paused ends both the pause and the exercise`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(2_000)
        h.engine.pause()
        advance(1_000)
        h.engine.skip()
        assertEquals(Phase.REST, h.state.phase)
        val segments = h.store.details[id]!!.segments
        assertEquals(
            listOf(
                listOf(SegmentKind.EXERCISE, SegmentEnd.SKIP, 2_000L, 1_000L, 40_000L, 0),
                listOf(SegmentKind.PAUSE, SegmentEnd.SKIP, 1_000L, 0L, null, 0),
            ),
            segments.filter { it.endedBy != null }.map { it.summary() },
        )
        // the rest that started is open: no end yet
        val open = segments.single { it.endedAt == null }
        assertEquals(SegmentKind.REST, open.kind)
        assertNull(open.endedBy)
        h.engine.stopForTest()
    }

    @Test
    fun `editing the running exercise changes its planned length`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(5_000)
        h.engine.updateWorkout(workout(leadIn = 0, rows = defaultRows.mapIndexed { i, r -> if (i == 0) r.copy(durationSec = 50) else r }))
        advance(45_000)
        val exercise = h.store.details[id]!!.segments.first { it.kind == SegmentKind.EXERCISE }
        assertEquals(listOf(SegmentKind.EXERCISE, SegmentEnd.TIMER, 50_000L, 0L, 50_000L, 0), exercise.summary())
        h.engine.stopForTest()
    }

    @Test
    fun `open segments are saved while the session runs`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(12_000) // saved every 5 s: last at 10 s
        val details = h.store.details[id]!!
        assertEquals(h.clock.wallBase + 10_000, details.savedAt)
        val open = details.segments.single()
        assertEquals(SegmentKind.EXERCISE, open.kind)
        assertNull(open.endedAt)
        assertEquals(10_000L, open.activeMs)
        h.engine.stopForTest()
    }

    @Test
    fun `after the app is closed the timeline closes at the last save and records the gap`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(12_000)
        val snap = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        val detailsAtDeath = h.store.details.toMap()
        h.engine.stopForTest()

        advance(60_000) // the app is gone for a minute
        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.store.details.putAll(detailsAtDeath)
        h2.engine.restore(snap, w)
        assertEquals("a", h2.state.noteTarget?.rowId)
        advance(1_000)
        h2.engine.resume()
        advance(snap.remainingMs!!)
        assertEquals(Phase.REST, h2.state.phase)

        val segments = h2.store.details[id]!!.segments
        val wall = h.clock.wallBase
        assertEquals(listOf(SegmentKind.EXERCISE, SegmentEnd.APP_CLOSED, 10_000L, 0L, 40_000L, 0), segments[0].summary())
        assertEquals(wall + 10_000, segments[0].endedAt)
        assertEquals(listOf(SegmentKind.APP_CLOSED, SegmentEnd.REOPENED, 62_000L, 0L, null, 0), segments[1].summary())
        assertEquals(wall + 10_000, segments[1].startedAt)
        assertEquals(listOf(SegmentKind.PAUSE, SegmentEnd.RESUMED, 1_000L, 0L, null, 0), segments[2].summary())
        // the exercise continues in a new segment planned for what was left
        assertEquals(listOf(SegmentKind.EXERCISE, SegmentEnd.TIMER, snap.remainingMs!!, 0L, snap.remainingMs!!, 0), segments[3].summary())
        h2.engine.stopForTest()
    }

    @Test
    fun `a pause cut short by the app closing keeps the length it had at the last save`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(3_000)
        h.engine.pause()
        advance(20_000) // still saved every 5 s while paused
        val snap = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        val detailsAtDeath = h.store.details.toMap()
        h.engine.stopForTest()

        advance(10_000)
        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.store.details.putAll(detailsAtDeath)
        h2.engine.restore(snap, w)
        val segments = h2.store.details[id]!!.segments
        val wall = h.clock.wallBase
        assertEquals(listOf(SegmentKind.EXERCISE, SegmentEnd.APP_CLOSED, 3_000L, 20_000L, 40_000L, 0), segments[0].summary())
        assertEquals(listOf(SegmentKind.PAUSE, SegmentEnd.APP_CLOSED, 20_000L, 0L, null, 0), segments[1].summary())
        assertEquals(wall + 23_000, segments[2].startedAt) // App closed from the last save
        assertEquals(listOf(SegmentKind.APP_CLOSED, SegmentEnd.REOPENED, 10_000L, 0L, null, 0), segments[2].summary())
        h2.engine.stopForTest()
    }

    @Test
    fun `after a resume, edits keep the continued segment planned for what was left`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(12_000) // saved at 10 s
        val snap = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        val detailsAtDeath = h.store.details.toMap()
        h.engine.stopForTest()

        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.store.details.putAll(detailsAtDeath)
        h2.engine.restore(snap, w)
        h2.engine.resume()
        fun open() = h2.store.details[id]!!.segments.last()
        h2.engine.updateWorkout(w.copy(rows = defaultRows.mapIndexed { i, r -> if (i == 2) r.copy(notes = "edited") else r }))
        advance(1_000)
        assertEquals(30_000L, open().plannedMs) // a notes edit changes nothing
        h2.engine.updateWorkout(w.copy(rows = defaultRows.mapIndexed { i, r -> if (i == 0) r.copy(durationSec = 50) else r }))
        advance(1_000)
        assertEquals(40_000L, open().plannedMs) // 50 s in all, 10 s of it ran before the app closed
        h2.engine.stopForTest()
    }

    @Test
    fun `discarding during an announcement does not start the exercise`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap() // Push-ups announced, GO chime waiting for the announcement
        advance(1_000)
        h.engine.endSession(keepLog = false)
        assertEquals(Phase.IDLE, h.state.phase)
        assertTrue(h.cues.chimes.none { it == ChimeKind.GO })
        assertTrue(h.store.details.isEmpty())
        assertNull(h.store.snapshot)
    }

    @Test
    fun `not resuming closes the open segments as of the last save`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        val id = h.state.sessionId!!
        advance(7_000)
        val snap = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        val detailsAtDeath = h.store.details.toMap()
        h.engine.stopForTest()

        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.store.details.putAll(detailsAtDeath)
        h2.engine.discardSnapshot(snap)
        val segments = h2.store.details[id]!!.segments
        assertNotNull(segments.single().endedAt)
        assertEquals(SegmentEnd.APP_CLOSED, segments.single().endedBy)
        assertEquals(5_000L, segments.single().activeMs)
    }
}
