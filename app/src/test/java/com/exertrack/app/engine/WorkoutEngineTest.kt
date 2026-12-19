package com.exertrack.app.engine

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkoutEngineTest {

    private class FakeClock(private val scheduler: TestCoroutineScheduler) : Clock {
        val wallBase = 1_800_000_000_000L
        override fun elapsedRealtime(): Long = scheduler.currentTime
        override fun wallTime(): Long = wallBase + scheduler.currentTime
    }

    private class FakeCues : Cues {
        val chimes = mutableListOf<ChimeKind>()
        val spoken = mutableListOf<String>()
        var prepared = 0
        var stops = 0
        /** When false, an utterance only completes when [finishSpeech] is called (or speech is stopped). */
        var autoComplete = true
        private val pendingDone = ArrayDeque<() -> Unit>()
        override fun chime(kind: ChimeKind) { chimes += kind }
        override fun speak(text: String, interrupt: Boolean, onDone: (() -> Unit)?) {
            spoken += text
            if (onDone == null) return
            if (autoComplete) onDone() else pendingDone.addLast(onDone)
        }
        /** Complete every utterance still "playing", like the real speaker does at the end of speech or on stop. */
        fun finishSpeech() { while (pendingDone.isNotEmpty()) pendingDone.removeFirst().invoke() }
        override fun stopSpeaking() { stops++; finishSpeech() }
        override fun prepare() { prepared++ }
    }

    private class FakeStore : SessionStore {
        var snapshot: SessionSnapshot? = null
        var snapshotWrites = 0
        val log = LinkedHashMap<String, LogEntry>()
        val touched = mutableListOf<String>()
        override fun saveSnapshot(snapshot: SessionSnapshot?) { this.snapshot = snapshot; snapshotWrites++ }
        override fun upsertLog(entry: LogEntry) { log[entry.id] = entry }
        override fun deleteLog(entryId: String) { log.remove(entryId); details.remove(entryId) }
        override fun findLog(entryId: String): LogEntry? = log[entryId]
        override fun touchWorkoutUsed(workoutId: String, at: Long) { touched += workoutId }
        val details = LinkedHashMap<String, SessionDetails>()
        override fun findDetails(sessionId: String): SessionDetails? = details[sessionId]
        override fun saveTimeline(sessionId: String, segments: List<Segment>, savedAt: Long) {
            details[sessionId] = (details[sessionId] ?: SessionDetails(sessionId)).copy(segments = segments, savedAt = savedAt)
        }
    }

    private class Harness(scope: TestScope, settings: Settings = Settings()) {
        val clock = FakeClock(scope.testScheduler)
        val cues = FakeCues()
        val store = FakeStore()
        var settings = settings
        val engine = WorkoutEngine(clock, cues, store, { this.settings }, scope, { "UTC" })
        val state get() = engine.state.value
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun workout(rounds: Int = 1, leadIn: Int = 3, rows: List<WorkoutRow> = defaultRows) = Workout(
        id = "w1", name = "Test", rows = rows, rounds = rounds, leadInSec = leadIn, createdAt = 0, updatedAt = 0,
    )

    /** Steps 0 to 4: an exercise, a timed rest, an untimed exercise, a rest until tapped, an exercise. */
    private val defaultRows = listOf(
        WorkoutRow(id = "a", name = "Push-ups", durationSec = 40),
        WorkoutRow.rest(15, id = "r1"),
        WorkoutRow(id = "b", name = "Plank", notes = "10 reps"),
        WorkoutRow.rest(null, id = "r2"),
        WorkoutRow(id = "c", name = "Squats", durationSec = 10),
    )

    @Test
    fun `idle shows the workout and start enters the lead-in`() = runTest {
        val h = Harness(this)
        h.engine.load(workout())
        assertEquals(Phase.IDLE, h.state.phase)
        assertEquals("Test", h.state.workout?.name)

        h.engine.primaryTap()
        assertEquals(Phase.LEAD_IN, h.state.phase)
        assertEquals(0, h.state.stepIndex)
        assertEquals(3000L, h.state.remainingMs)
        assertEquals(listOf("Push-ups, 40 seconds"), h.cues.spoken)
        assertEquals(1, h.cues.prepared)
        assertEquals(listOf("w1"), h.store.touched)
        assertEquals(1, h.store.log.size)
        assertEquals(SessionStatus.IN_PROGRESS, h.store.log.values.first().status)
        assertNotNull(h.store.snapshot)
        h.engine.stopForTest()
    }

    @Test
    fun `lead-in ticks 3-2-1 then go chime starts the exercise`() = runTest {
        val h = Harness(this)
        h.engine.load(workout())
        h.engine.primaryTap()
        advance(3000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(40_000L, h.state.remainingMs)
        assertEquals(listOf(ChimeKind.TICK, ChimeKind.TICK, ChimeKind.TICK, ChimeKind.GO), h.cues.chimes)
        // no extra speech at go after a lead-in that already announced the exercise
        assertEquals(listOf("Push-ups, 40 seconds"), h.cues.spoken)
        h.engine.stopForTest()
    }

    @Test
    fun `a timed exercise rolls into its rest and the rest into the next exercise`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        assertEquals(Phase.EXERCISE, h.state.phase)
        h.cues.chimes.clear(); h.cues.spoken.clear()

        advance(40_000)
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(1, h.state.stepIndex)
        assertEquals(15_000L, h.state.remainingMs)
        assertEquals(setOf(0), h.state.completedSteps)
        assertTrue(h.cues.chimes.contains(ChimeKind.DONE))
        assertEquals("Rest, 15 seconds. Next: Plank, until done.", h.cues.spoken.last())
        assertEquals(1, h.store.log.values.first().completedSteps)
        // the rest is what runs; the exercise on its way is the second of three
        assertEquals("Rest", h.state.currentRow?.name)
        assertEquals("Plank", h.state.exerciseRow?.name)
        assertEquals(2, h.state.exerciseNumber)

        h.cues.chimes.clear()
        val spokenBefore = h.cues.spoken.size
        advance(15_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(2, h.state.stepIndex)
        assertNull(h.state.remainingMs) // untimed
        // the rest is over too, but only exercises are counted
        assertEquals(setOf(0, 1), h.state.completedSteps)
        assertEquals(1, h.state.completedCount)
        assertEquals(1, h.store.log.values.first().completedSteps)
        assertEquals(3, h.store.log.values.first().totalSteps)
        assertEquals(3, h.store.log.values.first().rowCount)
        assertFalse(h.cues.chimes.contains(ChimeKind.DONE)) // that one is for exercises
        assertEquals(ChimeKind.GO, h.cues.chimes.last())
        // the rest announcement already named the exercise, so nothing more is said at go
        assertEquals(spokenBefore, h.cues.spoken.size)
        h.engine.stopForTest()
    }

    @Test
    fun `a countdown waits for its announcement before it starts`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout())
        h.engine.primaryTap()
        assertEquals(Phase.LEAD_IN, h.state.phase)
        assertTrue(h.state.announcing)
        assertEquals(listOf("Push-ups, 40 seconds"), h.cues.spoken)

        advance(2_000)
        assertEquals(3000L, h.state.remainingMs) // held at its full value while speaking
        assertTrue(h.cues.chimes.isEmpty())

        h.cues.finishSpeech()
        assertFalse(h.state.announcing)
        advance(3_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(listOf(ChimeKind.TICK, ChimeKind.TICK, ChimeKind.TICK, ChimeKind.GO), h.cues.chimes)
        h.engine.stopForTest()
    }

    @Test
    fun `an announced exercise plays its go chime only after the announcement`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap() // no lead-in: the exercise itself is announced first
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertTrue(h.state.announcing)
        assertTrue(h.cues.chimes.isEmpty())
        advance(1_500)
        assertEquals(40_000L, h.state.remainingMs)

        h.cues.finishSpeech()
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        assertFalse(h.state.announcing)
        advance(40_000)
        assertEquals(Phase.REST, h.state.phase)
        assertTrue(h.state.announcing) // the rest waits for its own announcement
        assertEquals(15_000L, h.state.remainingMs)
        advance(4_000)
        assertEquals(15_000L, h.state.remainingMs)
        h.cues.finishSpeech()
        advance(15_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(2, h.state.stepIndex)
        h.engine.stopForTest()
    }

    @Test
    fun `an exercise straight after an exercise is announced and gets its own go chime`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "Row", durationSec = 10),
            WorkoutRow(id = "b", name = "Squats", durationSec = 30),
        )
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(rows = rows))
        h.engine.primaryTap()
        h.cues.finishSpeech()
        advance(3_000) // lead-in over -> Row
        h.cues.chimes.clear()
        advance(10_000)
        assertEquals(Phase.EXERCISE, h.state.phase) // no lead-in and no rest in between
        assertEquals(1, h.state.stepIndex)
        assertEquals("Squats, 30 seconds", h.cues.spoken.last())
        assertTrue(h.state.announcing)
        assertEquals(ChimeKind.DONE, h.cues.chimes.last())
        h.cues.finishSpeech()
        assertEquals(ChimeKind.GO, h.cues.chimes.last())
        advance(1_000)
        assertEquals(29_000L, h.state.remainingMs)
        h.engine.stopForTest()
    }

    @Test
    fun `without speech an exercise straight after an exercise starts on the go chime alone`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "Row", durationSec = 10),
            WorkoutRow(id = "b", name = "Squats", durationSec = 30),
            WorkoutRow.rest(5, id = "r"),
            WorkoutRow(id = "c", name = "Lunges", durationSec = 30),
        )
        val h = Harness(this, Settings(speechEnabled = false, warningTicks = false))
        h.engine.load(workout(leadIn = 0, rows = rows))
        h.engine.primaryTap()
        h.cues.chimes.clear()
        advance(10_000)
        assertEquals(1, h.state.stepIndex)
        assertEquals(30_000L, h.state.remainingMs)
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        advance(30_000) // Squats done -> rest
        assertEquals(listOf(ChimeKind.GO, ChimeKind.DONE), h.cues.chimes)
        h.engine.stopForTest()
    }

    @Test
    fun `a double tap on Done does not end the next exercise too`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "Push-ups"),
            WorkoutRow(id = "b", name = "Pull-ups"),
            WorkoutRow(id = "c", name = "Dips"),
        )
        val h = Harness(this, Settings(speechEnabled = false))
        h.engine.load(workout(leadIn = 0, rows = rows))
        h.engine.primaryTap()
        advance(20_000)
        h.engine.primaryTap()
        advance(200)
        h.engine.primaryTap() // the second half of a double tap
        assertEquals(1, h.state.stepIndex)
        assertEquals(setOf(0), h.state.completedSteps)
        advance(600)
        h.engine.primaryTap()
        assertEquals(2, h.state.stepIndex)
        h.engine.skip() // Skip is deliberate and works at once
        assertEquals(Phase.FINISHED, h.state.phase)
        assertEquals(3, h.state.finishedEntry?.completedSteps)
    }

    @Test
    fun `a tap meant to cut an announcement short does not end an untimed exercise that just began`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0, rows = listOf(WorkoutRow(id = "a", name = "Push-ups"), WorkoutRow(id = "b", name = "Dips"))))
        h.engine.primaryTap()
        advance(2_000)
        h.cues.finishSpeech() // the announcement ends just before the tap lands
        advance(100)
        h.engine.primaryTap()
        assertEquals(0, h.state.stepIndex)
        assertTrue(h.state.completedSteps.isEmpty())
        h.engine.stopForTest()
    }

    @Test
    fun `a rest longer than 15 seconds announces the exercise again when it ends`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "Row", durationSec = 10),
            WorkoutRow.rest(20, id = "r"),
            WorkoutRow(id = "b", name = "Squats", durationSec = 30),
        )
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0, rows = rows))
        h.engine.primaryTap()
        h.cues.finishSpeech() // "Row, 10 seconds"
        advance(10_000) // -> REST 20 s, announced
        assertEquals(Phase.REST, h.state.phase)
        assertEquals("Rest, 20 seconds. Next: Squats, 30 seconds.", h.cues.spoken.last())
        h.cues.finishSpeech()
        h.cues.chimes.clear()
        advance(20_000) // rest over: the exercise is announced again and its clock waits
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertTrue(h.state.announcing)
        assertEquals("Squats, 30 seconds", h.cues.spoken.last())
        // only the rest's 3-2-1 warning ticks so far; the GO chime waits for the announcement
        assertFalse(h.cues.chimes.contains(ChimeKind.GO))
        advance(1_000)
        assertEquals(30_000L, h.state.remainingMs)
        h.cues.finishSpeech()
        assertEquals(ChimeKind.GO, h.cues.chimes.last())
        advance(1_000)
        assertEquals(29_000L, h.state.remainingMs)
        h.engine.stopForTest()
    }

    @Test
    fun `a tap during the announcement starts the clock right away`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        assertTrue(h.state.announcing)
        advance(1_000) // past the post-transition debounce
        h.engine.primaryTap()
        assertFalse(h.state.announcing)
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        assertEquals(1, h.cues.stops)
        advance(1_000)
        assertEquals(39_000L, h.state.remainingMs)
        h.engine.stopForTest()
    }

    @Test
    fun `a hold releases on its own if the speech engine never reports back`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout())
        h.engine.primaryTap()
        advance(WorkoutEngine.ANNOUNCE_TIMEOUT_MS + 100)
        assertFalse(h.state.announcing)
        advance(2_900)
        assertEquals(Phase.EXERCISE, h.state.phase)
        h.engine.stopForTest()
    }

    @Test
    fun `pausing during the announcement keeps the go chime for the resume`() = runTest {
        val h = Harness(this)
        h.cues.autoComplete = false
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        h.engine.pause()
        assertTrue(h.state.paused)
        assertFalse(h.state.announcing)
        assertTrue(h.cues.chimes.isEmpty())
        advance(3_000)
        assertEquals(40_000L, h.state.remainingMs)
        h.engine.resume()
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        advance(1_000)
        assertEquals(39_000L, h.state.remainingMs)
        h.engine.stopForTest()
    }

    @Test
    fun `an untimed exercise and an untimed rest both count up until tapped`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 3))
        h.engine.jumpTo(2)
        assertEquals(Phase.LEAD_IN, h.state.phase)
        advance(3_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertTrue(h.state.isUntimedExercise)
        advance(5_000)
        assertEquals(5_000L, h.state.phaseElapsedMs)

        h.engine.primaryTap() // Done
        assertEquals(Phase.REST, h.state.phase)
        assertTrue(h.state.isUntimedRest)
        assertNull(h.state.remainingMs)
        assertEquals(3, h.state.stepIndex)
        assertEquals(setOf(2), h.state.completedSteps)
        assertEquals("Rest. Next: Squats, 10 seconds. Tap when ready.", h.cues.spoken.last())

        advance(7_000)
        assertEquals(7_000L, h.state.phaseElapsedMs)
        h.engine.pause() // nothing to pause while counting up
        assertFalse(h.state.paused)
        h.engine.primaryTap() // the rest ends and rolls straight into the exercise, without a lead-in
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(4, h.state.stepIndex)
        assertEquals(10_000L, h.state.remainingMs)
        assertEquals("Squats, 10 seconds", h.cues.spoken.last())
        h.engine.stopForTest()
    }

    @Test
    fun `two rests in a row run one after the other`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "Row", durationSec = 10),
            WorkoutRow.rest(20, id = "r1"),
            WorkoutRow.rest(5, id = "r2", notes = "Change plates"),
            WorkoutRow(id = "b", name = "Squats", durationSec = 30),
        )
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0, rows = rows))
        h.engine.primaryTap()
        advance(10_000)
        assertEquals("Rest, 20 seconds.", h.cues.spoken.last()) // the exercise is not next yet
        assertEquals("Squats", h.state.exerciseRow?.name)
        advance(20_000)
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(2, h.state.stepIndex)
        assertEquals("Rest, 5 seconds. Next: Squats, 30 seconds.", h.cues.spoken.last())
        advance(5_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(3, h.state.stepIndex)
        h.engine.stopForTest()
    }

    @Test
    fun `a workout can begin with a rest, which gets no lead-in`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(rows = listOf(WorkoutRow.rest(10, id = "r"), WorkoutRow(id = "a", name = "Row", durationSec = 10))))
        h.engine.primaryTap()
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(10_000L, h.state.remainingMs)
        advance(10_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        advance(10_000)
        assertEquals(Phase.FINISHED, h.state.phase)
        assertEquals(1, h.state.finishedEntry?.totalSteps)
    }

    @Test
    fun `a workout of nothing but rests does not start`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(rows = listOf(WorkoutRow.rest(10), WorkoutRow.rest(null))))
        h.engine.primaryTap()
        h.engine.jumpTo(1)
        assertEquals(Phase.IDLE, h.state.phase)
        assertTrue(h.store.log.isEmpty())
    }

    @Test
    fun `pause freezes the countdown and resume continues it`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(10_000)
        assertEquals(30_000L, h.state.remainingMs)

        h.engine.primaryTap() // pause
        assertTrue(h.state.paused)
        advance(20_000)
        assertEquals(30_000L, h.state.remainingMs)
        assertEquals(20_000L, h.state.pausedMs)
        assertEquals(Phase.EXERCISE, h.state.phase)

        h.engine.primaryTap() // resume
        assertFalse(h.state.paused)
        advance(30_000)
        assertEquals(Phase.REST, h.state.phase)
        h.engine.stopForTest()
    }

    @Test
    fun `skip ends an exercise early and counts it as completed`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(5_000)
        h.engine.skip()
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(setOf(0), h.state.completedSteps)

        h.cues.chimes.clear()
        h.engine.skip() // cut the rest short
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(2, h.state.stepIndex)
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        h.engine.skip() // the untimed exercise -> the rest until tapped
        assertTrue(h.state.isUntimedRest)
        h.engine.skip()
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(4, h.state.stepIndex)
        h.engine.stopForTest()
    }

    @Test
    fun `back goes to the previous item, an exercise with its lead-in and a rest without`() = runTest {
        val h = Harness(this)
        h.engine.load(workout())
        h.engine.primaryTap()
        advance(3000)
        advance(40_000) // -> rest
        advance(15_000) // -> Plank
        assertEquals(2, h.state.stepIndex)
        h.engine.back()
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(1, h.state.stepIndex)
        assertEquals(15_000L, h.state.remainingMs)
        h.engine.back()
        assertEquals(Phase.LEAD_IN, h.state.phase)
        assertEquals(0, h.state.stepIndex)
        assertEquals(3000L, h.state.remainingMs)
        // what was completed stays counted, once
        assertEquals(setOf(0, 1), h.state.completedSteps)
        assertEquals(1, h.store.log.values.first().completedSteps)

        h.engine.back() // from step 0 restarts step 0
        assertEquals(0, h.state.stepIndex)
        assertEquals(Phase.LEAD_IN, h.state.phase)
        h.engine.stopForTest()
    }

    @Test
    fun `finishing the last step completes the session and closes the log`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.jumpTo(4)
        assertEquals(Phase.EXERCISE, h.state.phase)
        advance(10_000)
        assertEquals(Phase.FINISHED, h.state.phase)
        assertEquals(ChimeKind.COMPLETE, h.cues.chimes.last())
        assertEquals("Workout complete", h.cues.spoken.last())
        val entry = h.state.finishedEntry
        assertNotNull(entry)
        assertEquals(SessionStatus.COMPLETED, entry!!.status)
        assertEquals(1, entry.completedSteps)
        assertEquals(3, entry.totalSteps)
        assertEquals(10, entry.elapsedSec)
        assertNotNull(entry.finishedAt)
        assertNull(h.store.snapshot)
        assertEquals(entry, h.store.log[entry.id])

        h.engine.acknowledgeFinished()
        assertEquals(Phase.IDLE, h.state.phase)
        assertEquals("Test", h.state.workout?.name)
    }

    @Test
    fun `rounds repeat the row list and a rest at its end runs between rounds only`() = runTest {
        val rows = listOf(
            WorkoutRow(id = "a", name = "A", durationSec = 5),
            WorkoutRow.rest(null, id = "r1"),
            WorkoutRow(id = "b", name = "B", durationSec = 5),
            WorkoutRow.rest(4, id = "r2"),
        )
        val h = Harness(this)
        h.engine.load(workout(rounds = 2, leadIn = 0, rows = rows))
        assertEquals(7, h.state.totalSteps)
        h.engine.primaryTap()
        advance(5_000) // A done -> rest until tapped
        assertTrue(h.state.isUntimedRest)
        advance(1_000) // clear the post-transition debounce window
        h.engine.primaryTap()
        assertEquals(Phase.EXERCISE, h.state.phase)
        advance(5_000) // B done -> the rest at the end of the list -> A of round 2
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(3, h.state.stepIndex)
        assertEquals(0, h.state.round)
        assertEquals("A", h.state.exerciseRow?.name)
        assertEquals(1, h.state.exerciseNumber)
        assertEquals(1, h.state.exerciseRound)
        assertEquals("Rest, 4 seconds. Next: A, 5 seconds.", h.cues.spoken.last())
        advance(4_000)
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(1, h.state.round)
        assertEquals("A", h.state.currentRow?.name)
        advance(5_000)
        assertTrue(h.state.isUntimedRest)
        advance(1_000)
        h.engine.primaryTap()
        advance(5_000) // B of round 2 is the end: the last rest has nothing to lead into
        assertEquals(Phase.FINISHED, h.state.phase)
        assertEquals(4, h.state.finishedEntry?.completedSteps)
        assertEquals(4, h.state.finishedEntry?.totalSteps)
        assertEquals(2, h.state.finishedEntry?.rowCount)
    }

    @Test
    fun `a tap right after an automatic transition is ignored`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(40_000) // auto -> REST
        assertEquals(Phase.REST, h.state.phase)
        h.engine.primaryTap() // within 600 ms: ignored
        assertFalse(h.state.paused)
        advance(700)
        h.engine.primaryTap()
        assertTrue(h.state.paused)
        h.engine.stopForTest()
    }

    @Test
    fun `editing the running exercise's duration adjusts the clock`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(10_000)
        assertEquals(30_000L, h.state.remainingMs)

        val longer = w.copy(rows = w.rows.map { if (it.id == "a") it.copy(durationSec = 60) else it })
        h.engine.updateWorkout(longer)
        assertEquals(50_000L, h.state.remainingMs)
        assertEquals(Phase.EXERCISE, h.state.phase)

        val shorter = w.copy(rows = w.rows.map { if (it.id == "a") it.copy(durationSec = 5) else it })
        h.engine.updateWorkout(shorter)
        assertEquals(Phase.REST, h.state.phase) // completed immediately
        assertEquals(setOf(0), h.state.completedSteps)
        h.engine.stopForTest()
    }

    @Test
    fun `editing the running rest adjusts its clock, opens it or ends it`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        fun withRest(sec: Int?) = w.copy(rows = w.rows.map { if (it.id == "r1") it.copy(durationSec = sec) else it })
        h.engine.load(w)
        h.engine.primaryTap()
        advance(40_000)
        advance(5_000)
        assertEquals(10_000L, h.state.remainingMs)

        h.engine.updateWorkout(withRest(30))
        assertEquals(25_000L, h.state.remainingMs)

        h.engine.pause()
        h.engine.updateWorkout(withRest(null)) // now it waits for a tap, so there is nothing to pause
        assertEquals(Phase.REST, h.state.phase)
        assertTrue(h.state.isUntimedRest)
        assertFalse(h.state.paused)
        assertNull(h.state.remainingMs)

        h.engine.updateWorkout(withRest(4)) // it has already been longer than that: on to the exercise
        assertEquals(Phase.EXERCISE, h.state.phase)
        assertEquals(2, h.state.stepIndex)
        h.engine.stopForTest()
    }

    @Test
    fun `an exercise turned into a rest while it runs starts over as a rest`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(10_000)
        h.engine.updateWorkout(w.copy(rows = w.rows.map { if (it.id == "a") WorkoutRow.rest(40, id = "a") else it }))
        assertEquals(Phase.REST, h.state.phase)
        assertEquals(0, h.state.stepIndex)
        assertEquals(40_000L, h.state.remainingMs)
        assertEquals(2, h.store.log.values.first().totalSteps)
        h.engine.stopForTest()
    }

    @Test
    fun `a session whose workout loses its last exercise ends and stays in the log`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(41_000)
        h.engine.updateWorkout(w.copy(rows = listOf(WorkoutRow.rest(10))))
        assertEquals(Phase.FINISHED, h.state.phase)
        val entry = h.store.log.values.single()
        assertEquals(SessionStatus.STOPPED, entry.status)
        assertEquals(1, entry.completedSteps)
        assertEquals(3, entry.totalSteps)
    }

    @Test
    fun `end and log stops the session and keeps the entry, discard deletes it`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(3_000)
        val id = h.state.sessionId!!
        h.engine.endSession(keepLog = true)
        assertEquals(Phase.FINISHED, h.state.phase)
        assertEquals(SessionStatus.STOPPED, h.state.finishedEntry?.status)
        assertEquals(SessionStatus.STOPPED, h.store.log[id]?.status)
        assertNull(h.store.snapshot)
        h.engine.acknowledgeFinished()

        h.engine.primaryTap()
        val id2 = h.state.sessionId!!
        val stopsBefore = h.cues.stops
        h.engine.endSession(keepLog = false)
        assertEquals(Phase.IDLE, h.state.phase)
        assertNull(h.store.log[id2])
        assertNull(h.store.snapshot)
        assertEquals(stopsBefore + 1, h.cues.stops) // discarding also silences speech in progress
    }

    @Test
    fun `loading a different workout after a finish returns to IDLE with that workout`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.jumpTo(4)
        advance(10_000)
        assertEquals(Phase.FINISHED, h.state.phase)
        // re-opening the same workout keeps the completion dialog
        h.engine.load(workout(leadIn = 0))
        assertEquals(Phase.FINISHED, h.state.phase)
        assertNotNull(h.state.finishedEntry)

        val other = workout(leadIn = 0).copy(id = "other", name = "Other")
        h.engine.load(other)
        assertEquals(Phase.IDLE, h.state.phase)
        assertEquals("other", h.state.workout?.id)
        assertNull(h.state.finishedEntry)
        assertTrue(h.state.completedSteps.isEmpty())
    }

    @Test
    fun `notes edited on the log entry mid-session survive the engine's updates`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(5_000)
        val id = h.state.sessionId!!
        h.store.log[id] = h.store.log[id]!!.copy(notes = "felt strong")
        advance(35_000) // step completes -> updateLog
        assertEquals("felt strong", h.store.log[id]?.notes)
        h.engine.endSession(keepLog = true)
        assertEquals("felt strong", h.store.log[id]?.notes)
        assertEquals("felt strong", h.state.finishedEntry?.notes)
    }

    @Test
    fun `resuming does not replay the warning tick for the second on screen`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(37_600) // 2.4 s left: the "3" tick has played
        val ticksBefore = h.cues.chimes.count { it == ChimeKind.TICK }
        h.engine.pause()
        advance(5_000)
        h.engine.resume()
        advance(300)
        assertEquals(ticksBefore, h.cues.chimes.count { it == ChimeKind.TICK })
        advance(200) // crosses into the "2" second
        assertEquals(ticksBefore + 1, h.cues.chimes.count { it == ChimeKind.TICK })
        h.engine.stopForTest()
    }

    @Test
    fun `snapshot restores paused with the saved remaining time`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(12_000)
        val snap = h.store.snapshot!!
        assertEquals(Phase.EXERCISE, snap.phase)
        assertTrue(snap.remainingMs!! <= 30_000L && snap.remainingMs!! >= 25_000L)

        // simulate process death: a fresh engine
        val h2 = Harness(this)
        h2.store.log.putAll(h.store.log)
        h2.engine.restore(snap, w)
        assertEquals(Phase.EXERCISE, h2.state.phase)
        assertTrue(h2.state.paused)
        assertEquals(snap.remainingMs, h2.state.remainingMs)
        assertEquals(snap.sessionId, h2.state.sessionId)
        h2.engine.resume()
        advance(snap.remainingMs!!)
        assertEquals(Phase.REST, h2.state.phase)
        h.engine.stopForTest()
        h2.engine.stopForTest()
    }

    @Test
    fun `rests come back from a snapshot too, timed ones paused and untimed ones counting on`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(40_000)
        advance(10_000) // 5 s of the rest left
        val timed = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        advance(5_000)
        h.engine.skip() // -> the rest until tapped
        advance(5_000)
        val untimed = h.store.snapshot!!
        h.engine.stopForTest()

        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.engine.restore(timed, w)
        assertEquals(Phase.REST, h2.state.phase)
        assertEquals(1, h2.state.stepIndex)
        assertTrue(h2.state.paused)
        assertEquals(timed.remainingMs, h2.state.remainingMs)
        h2.engine.stopForTest()

        h2.engine.restore(untimed, w)
        assertTrue(h2.state.isUntimedRest)
        assertFalse(h2.state.paused)
        advance(1_000)
        assertEquals(untimed.phaseElapsedMs + 1_000, h2.state.phaseElapsedMs)
        h2.engine.stopForTest()
    }

    @Test
    fun `a session from before rests were rows is closed, not resumed`() = runTest {
        val h = Harness(this)
        val w = workout(leadIn = 0)
        h.engine.load(w)
        h.engine.primaryTap()
        advance(41_000)
        val logAtDeath = h.store.log.toMap()
        val old = h.store.snapshot!!.copy(phase = Phase.IDLE) // how such a snapshot is read
        assertFalse(old.canResume)
        h.engine.stopForTest()

        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.engine.restore(old, w)
        assertEquals(Phase.IDLE, h2.state.phase)
        val entry = h2.store.log.values.single()
        assertEquals(SessionStatus.INTERRUPTED, entry.status)
        assertEquals(1, entry.completedSteps)
        assertNull(h2.store.snapshot)
    }

    @Test
    fun `discarding a snapshot marks the log entry interrupted`() = runTest {
        val h = Harness(this)
        h.engine.load(workout(leadIn = 0))
        h.engine.primaryTap()
        advance(6_000)
        val snap = h.store.snapshot!!
        val logAtDeath = h.store.log.toMap()
        h.engine.stopForTest()

        val h2 = Harness(this)
        h2.store.log.putAll(logAtDeath)
        h2.engine.discardSnapshot(snap)
        val entry = h2.store.log[snap.sessionId]!!
        assertEquals(SessionStatus.INTERRUPTED, entry.status)
        assertEquals(snap.savedAtWall, entry.finishedAt)
        assertNull(h2.store.snapshot)
        assertEquals(Phase.IDLE, h2.state.phase)
    }

    @Test
    fun `speech is silent when disabled and ticks are silent when disabled`() = runTest {
        val h = Harness(this, Settings(speechEnabled = false, warningTicks = false))
        h.engine.load(workout())
        h.engine.primaryTap()
        advance(3000)
        assertTrue(h.cues.spoken.isEmpty())
        assertEquals(listOf(ChimeKind.GO), h.cues.chimes)
        h.engine.stopForTest()
    }

    @Test
    fun `estimated remaining counts the timed exercises and rests ahead`() = runTest {
        val h = Harness(this)
        h.engine.load(workout())
        // 40 + 15 rest + 0 (untimed) + 0 (rest until tapped) + 10 = 65
        assertEquals(65, h.state.estimatedRemainingSec())
        h.engine.primaryTap()
        assertEquals(68, h.state.estimatedRemainingSec()) // the lead-in comes on top
        advance(3_000)
        advance(10_000)
        assertEquals(55, h.state.estimatedRemainingSec())
        advance(30_000) // -> rest
        advance(5_000)
        assertEquals(20, h.state.estimatedRemainingSec())
        advance(10_000) // -> Plank, untimed
        assertEquals(10, h.state.estimatedRemainingSec())
        h.engine.stopForTest()
    }

    /** Cancel the ticker so runTest does not wait on an active coroutine. */
    private fun WorkoutEngine.stopForTest() {
        if (state.value.isActive) endSession(keepLog = false)
    }
}
