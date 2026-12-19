package com.exertrack.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What counts as a rest, and the step, number and length maths that follow from rests being rows. */
class WorkoutTest {

    private fun exercise(id: String, sec: Int? = null) = WorkoutRow(id = id, name = id.uppercase(), durationSec = sec)

    private fun workout(rounds: Int, vararg rows: WorkoutRow) =
        Workout(id = "w", name = "W", rows = rows.toList(), rounds = rounds, createdAt = 0, updatedAt = 0)

    @Test
    fun `a row named Rest becomes a rest, anything else stays an exercise`() {
        for (name in listOf("Rest", "rest", "  REST ")) {
            val row = WorkoutRow(name = name, durationSec = 30, notes = "Water").normalized()
            assertTrue(name, row.isRest)
            assertEquals("Rest", row.name)
            assertEquals(30, row.durationSec)
            assertEquals("Water", row.notes)
        }
        for (name in listOf("Rest-pause curls", "Rest 30", "Resting squat hold", "")) {
            assertFalse(name, WorkoutRow(name = name).normalized().isRest)
        }
        // A rest has nowhere to show a photo, so a row that has one stays what it is.
        val photo = RowMedia("a.jpg", MediaKind.IMAGE)
        assertFalse(WorkoutRow(name = "Rest", media = photo).normalized().isRest)
    }

    @Test
    fun `a zero or negative length means none, for rests too`() {
        assertNull(WorkoutRow(name = "Plank", durationSec = 0).normalized().durationSec)
        assertNull(WorkoutRow.rest(-5).normalized().durationSec)
        assertTrue(WorkoutRow.rest(0).isUntimed)
        assertFalse(WorkoutRow.rest(1).isUntimed)
    }

    @Test
    fun `rests are steps but are not counted or numbered`() {
        val w = workout(1, exercise("a", 40), WorkoutRow.rest(15), exercise("b"), WorkoutRow.rest(null), exercise("c", 10))
        assertEquals(5, w.totalSteps)
        assertEquals(3, w.exerciseCount)
        assertEquals(3, w.totalExercises)
        assertEquals(listOf(1, 0, 2, 0, 3), w.rows.indices.map { w.exerciseNumber(it) })
        assertEquals(0, w.exerciseNumber(99))
        assertEquals(listOf(0, 2, 2, 4, 4, null), (0..5).map { w.exerciseStepFrom(it) })
        assertEquals(65, w.estimatedSeconds())
    }

    @Test
    fun `rests at the end run between rounds only`() {
        val rows = arrayOf(exercise("a", 40), exercise("b", 20), WorkoutRow.rest(30), WorkoutRow.rest(5))
        val once = workout(1, *rows)
        assertEquals(2, once.totalSteps)
        assertEquals(60, once.estimatedSeconds())

        val three = workout(3, *rows)
        assertEquals(10, three.totalSteps)
        assertEquals(6, three.totalExercises)
        assertEquals(3 * 60 + 2 * 35, three.estimatedSeconds())
        // From the rests at the end of round 1 the next exercise is the first one of round 2.
        assertEquals(4, three.exerciseStepFrom(2))
        assertEquals(4, three.exerciseStepFrom(3))
    }

    @Test
    fun `without an exercise there is nothing to run`() {
        for (w in listOf(workout(2), workout(2, WorkoutRow.rest(30), WorkoutRow.rest(null)))) {
            assertEquals(0, w.totalSteps)
            assertEquals(0, w.totalExercises)
            assertEquals(0, w.estimatedSeconds())
            assertNull(w.exerciseStepFrom(0))
        }
    }

    @Test
    fun `a trigger stands for no rest at 1 second, a timed one above it and one until tapped when blank`() {
        assertNull(Triggers.restFor(1))
        assertEquals(2, Triggers.restFor(2)?.durationSec)
        assertEquals(90, Triggers.restFor(90)?.durationSec)
        for (blank in listOf(null, 0, -1)) {
            val rest = Triggers.restFor(blank)!!
            assertTrue(rest.isRest)
            assertNull(rest.durationSec)
        }
    }
}
