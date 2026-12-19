package com.exertrack.app.ui

import com.exertrack.app.data.MediaKind
import com.exertrack.app.data.RowMedia
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import com.exertrack.app.io.SheetTable
import com.exertrack.app.io.WorkoutTableParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the import screen says about a sheet and what a replaced workout keeps. */
class ImportModelTest {

    private fun item(vararg rows: List<String>) =
        SheetItem(index = 0, table = WorkoutTableParser.parse(SheetTable("Sheet", rows.toList())), defaultName = "Sheet", initialTarget = ImportTarget.NewWorkout)

    @Test
    fun theStatusLineCountsExercisesAndRests() {
        val restRows = item(listOf("Exercise", "Duration", "Notes"), listOf("Push-ups", "40", ""), listOf("Rest", "15", ""), listOf("Squats", "1:00:00", ""))
        assertEquals("2 exercises · 1 rest · 1 warning", restRows.statusLine(rounds = 1))
        assertEquals("Header row detected", restRows.headerVerdict)
        assertNull(restRows.blockedReason)

        val triggers = item(listOf("exercise", "duration", "trigger", "notes"), listOf("Push-ups", "40", "15", ""), listOf("Squats", "30", "60", ""))
        assertEquals("2 exercises · 1 rest", triggers.statusLine(rounds = 1))
        assertEquals("2 exercises · 2 rests", triggers.statusLine(rounds = 2)) // replacing a workout with two rounds
        assertEquals("Header row detected · triggers become rests", triggers.headerVerdict)
    }

    @Test
    fun aSheetWithoutExercisesOrWithProblemsIsBlocked() {
        val onlyRests = item(listOf("Rest", "15"), listOf("Rest", ""))
        assertTrue(onlyRests.isBlocked)
        assertEquals("No exercises in this sheet, skipped", onlyRests.blockedReason)

        val problems = item(listOf("Push-ups", "40"), listOf("Squats", "fast"), listOf("", "30"))
        assertEquals("2 problems in this sheet; fix the file and import again", problems.blockedReason)
        assertEquals("1 exercise · 2 problems", problems.statusLine(rounds = 1))

        assertEquals("Empty sheet, skipped", item().blockedReason)
        assertFalse(item(listOf("Push-ups", "40")).isBlocked)
    }

    @Test
    fun replacingAWorkoutUsesItsRounds() {
        val workouts = listOf(Workout(id = "w", name = "W", rows = emptyList(), rounds = 4, createdAt = 0, updatedAt = 0))
        assertEquals(4, roundsOf(ImportTarget.Replace("w"), workouts))
        assertEquals(1, roundsOf(ImportTarget.Replace("gone"), workouts))
        assertEquals(1, roundsOf(ImportTarget.NewWorkout, workouts))
    }

    @Test
    fun photosMoveToTheExerciseWithTheSameName() {
        val squat = RowMedia("squat.jpg", MediaKind.IMAGE)
        val old = listOf(WorkoutRow(name = "Squats", media = squat), WorkoutRow.rest(15), WorkoutRow(name = "Dips"))
        val new = listOf(WorkoutRow.rest(10), WorkoutRow(name = " squats "), WorkoutRow.rest(15), WorkoutRow(name = "Squats"))
        assertEquals(listOf(null, squat, null, null), carryOverMedia(old, new).map { it.media })
    }
}
