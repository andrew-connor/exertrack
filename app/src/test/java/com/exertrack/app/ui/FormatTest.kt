package com.exertrack.app.ui

import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import com.exertrack.app.engine.Phase
import com.exertrack.app.engine.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The texts that tell exercises and rests apart. */
class FormatTest {

    private val rows = listOf(
        WorkoutRow(id = "a", name = "Push-ups", durationSec = 40),
        WorkoutRow.rest(15, id = "r1"),
        WorkoutRow(id = "b", name = "Squats"),
        WorkoutRow.rest(60, id = "r2"),
    )

    private fun workout(rounds: Int, rows: List<WorkoutRow> = this.rows) =
        Workout(id = "w", name = "W", rows = rows, rounds = rounds, createdAt = 0, updatedAt = 0)

    private fun state(phase: Phase, step: Int, rounds: Int = 2, completed: Set<Int> = emptySet()) =
        SessionState(workout = workout(rounds), phase = phase, stepIndex = step, completedSteps = completed)

    @Test
    fun rowDurations() {
        assertEquals(listOf("0:40", "0:15", "untimed", "1:00"), rows.map(Format::rowDuration))
        assertEquals("until you tap", Format.rowDuration(WorkoutRow.rest(null)))
    }

    @Test
    fun countsNameRestsOnlyWhenThereAreAny() {
        assertEquals("2 exercises · 2 rests", Format.rowCounts(rows))
        assertEquals("1 exercise · 1 rest", Format.rowCounts(rows.take(2)))
        assertEquals("1 exercise", Format.rowCounts(rows.take(1)))
        assertEquals("0 exercises", Format.rowCounts(emptyList()))
    }

    @Test
    fun theSummaryCountsExercisesAndTimesEverything() {
        assertEquals("2 exercises · 55 s", Format.workoutSummary(workout(1)).replace("~", ""))
        // 2 x (40 + 15) and the rest at the end once, between the rounds
        assertEquals("2 exercises · 2 rounds · ~2 min", Format.workoutSummary(workout(2)))
        assertEquals("1 exercise", Format.workoutSummary(workout(1, listOf(WorkoutRow(name = "Squats")))))
    }

    @Test
    fun stepLabelsNumberExercisesOnly() {
        val squats = StepRef(round = 2, rowId = "b", rowName = "Squats", rowNumber = 2)
        val rest = StepRef(round = 2, rowId = "r1", rowName = "Rest", rowNumber = 0)
        assertEquals("2. Squats", Format.stepLabel(squats, rounds = 1))
        assertEquals("Round 2 · 2. Squats", Format.stepLabel(squats, rounds = 2))
        assertEquals("Rest", Format.stepLabel(rest, rounds = 1))
        assertEquals("Round 2 · Rest", Format.stepLabel(rest, rounds = 2))
    }

    @Test
    fun theCounterShowsTheExerciseARestLeadsInto() {
        fun shown(s: SessionState) = Format.counter(s) + ", " + Format.roundLabel(s)
        assertEquals("1/2, Round 1 of 2", shown(state(Phase.IDLE, 0)))
        assertEquals("1/2, Round 1 of 2", shown(state(Phase.EXERCISE, 0)))
        assertEquals("2/2, Round 1 of 2", shown(state(Phase.REST, 1)))
        assertEquals("2/2, Round 1 of 2", shown(state(Phase.EXERCISE, 2)))
        assertEquals("1/2, Round 2 of 2", shown(state(Phase.REST, 3)))
        assertEquals("2/2, Round 2 of 2", shown(state(Phase.EXERCISE, 6)))
        // Finished: the whole workout, or where it was stopped.
        assertEquals("2/2, Round 2 of 2", shown(state(Phase.FINISHED, 6, completed = (0..6).toSet())))
        assertEquals("1/2, Round 2 of 2", shown(state(Phase.FINISHED, 3, completed = setOf(0, 1, 2))))
        assertNull(Format.roundLabel(state(Phase.EXERCISE, 0, rounds = 1)))
        assertEquals("0/0", Format.counter(SessionState()))
    }

    @Test
    fun positionsAreNamedByTheirExercise() {
        assertEquals("at exercise 2 of 2, Squats", Format.position(workout(1), 2))
        assertEquals("in the rest before exercise 2 of 2, Squats", Format.position(workout(1), 1))
        assertEquals("in the rest before exercise 1 of 2, Push-ups (round 2 of 2)", Format.position(workout(2), 3))
        assertEquals("at exercise 1 of 2, Push-ups (round 2 of 2)", Format.position(workout(2), 4))
        assertEquals("at the start", Format.position(workout(1, emptyList()), 0))
    }
}
