package com.exertrack.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Workouts from before rests were rows are converted once and kept as they were, and several can be deleted at once. */
class RepositoryWorkoutsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val older = """
        {
          "schemaVersion": 1,
          "orderVersion": 1,
          "workouts": [
            {"id": "w1", "name": "frc", "rounds": 1, "leadInSec": 3, "notes": "Slow", "createdAt": 1, "updatedAt": 2, "lastUsedAt": 3,
             "sourceUri": "content://x", "sourceSheet": "frc", "rows": [
               {"id": "a", "name": "CARs", "durationSec": 60, "triggerSec": 10, "notes": "Both sides", "media": {"file": "a.jpg", "kind": "IMAGE"}},
               {"id": "b", "name": "PAILs", "durationSec": 30, "triggerSec": 1, "notes": "", "media": null},
               {"id": "c", "name": "RAILs", "durationSec": null, "triggerSec": null, "notes": "", "media": null},
               {"id": "d", "name": "Hold", "durationSec": 20, "triggerSec": null, "notes": "", "media": null}
             ]},
            {"id": "w2", "name": "lifts", "rounds": 3, "leadInSec": 0, "notes": "", "createdAt": 1, "updatedAt": 2, "lastUsedAt": null,
             "sourceUri": null, "sourceSheet": null, "rows": [
               {"id": "e", "name": "Squat", "durationSec": null, "triggerSec": 120, "notes": "", "media": null}
             ]}
          ]
        }
    """.trimIndent()

    private fun copies(dir: File): List<File> = dir.listFiles()!!.filter { it.name.startsWith("workouts.before-rest-rows-") }

    private fun outline(w: Workout): String = w.rows.joinToString(" | ") { "${it.name} ${it.durationSec ?: "-"}" }

    @Test
    fun `older workouts are converted on loading, and the file as it was is kept beside the new one`() {
        val dir = temp.newFolder()
        File(dir, "workouts.json").writeText(older)
        val repo = Repository(dir)
        repo.load(now = 0)

        val (frc, lifts) = repo.workouts.value
        assertEquals("CARs 60 | Rest 10 | PAILs 30 | RAILs - | Rest - | Hold 20", outline(frc))
        assertEquals("Squat - | Rest 120", outline(lifts)) // used between its three rounds
        // Everything else is untouched.
        assertEquals(
            Workout(
                id = "w1", name = "frc", rows = frc.rows, rounds = 1, leadInSec = 3, notes = "Slow",
                createdAt = 1, updatedAt = 2, lastUsedAt = 3, sourceUri = "content://x", sourceSheet = "frc",
            ),
            frc,
        )
        assertEquals(
            WorkoutRow(id = "a", name = "CARs", durationSec = 60, notes = "Both sides", media = RowMedia("a.jpg", MediaKind.IMAGE)),
            frc.rows.first(),
        )
        assertEquals(listOf("a", "b", "c", "d"), frc.rows.filter { !it.isRest }.map { it.id })

        repo.flush()
        assertEquals(older, copies(dir).single().readText())
        assertTrue(repo.unreadableCopies.isEmpty()) // nothing was wrong with the file
        assertTrue(Json.hasRestRows(JSONObject(File(dir, "workouts.json").readText())))
    }

    @Test
    fun `the conversion happens once`() {
        val dir = temp.newFolder()
        File(dir, "workouts.json").writeText(older)
        val first = Repository(dir)
        first.load(now = 0)
        first.flush()
        val text = File(dir, "workouts.json").readText()

        val second = Repository(dir)
        second.load(now = 86_400_000)
        second.flush()
        assertEquals(first.workouts.value, second.workouts.value) // the rests keep their ids
        assertEquals(text, File(dir, "workouts.json").readText())
        assertEquals(1, copies(dir).size)
    }

    @Test
    fun `a new installation has nothing to convert`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.flush()
        assertTrue(copies(dir).isEmpty())
        val sample = repo.workouts.value.single()
        assertEquals(7, sample.exerciseCount)
        assertTrue(sample.rows.any { it.isRest })
    }

    @Test
    fun `a file from before manual ordering is converted and ordered at once`() {
        val dir = temp.newFolder()
        File(dir, "workouts.json").writeText(JSONObject(older).apply { remove("orderVersion") }.toString())
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.flush()
        assertEquals(listOf("frc", "lifts"), repo.workouts.value.map { it.name })
        assertEquals(1, copies(dir).size)
        val again = Repository(dir)
        again.load(now = 0)
        assertEquals(repo.workouts.value, again.workouts.value)
    }

    @Test
    fun `saving a row named rest makes it a rest`() {
        val repo = Repository(temp.newFolder())
        repo.load(now = 0)
        val w = repo.newWorkout("zz", now = 0)
        val saved = repo.saveWorkout(w.copy(rows = listOf(WorkoutRow(name = "Squat"), WorkoutRow(id = "r", name = " rest", durationSec = 30))), now = 0)
        assertEquals(WorkoutRow.rest(30, id = "r"), saved.rows[1])
        assertEquals(saved, repo.workout(w.id))
    }

    @Test
    fun `several workouts are deleted at once and their log entries and everything else stay`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        val sample = repo.workouts.value.single().id
        fun workout(id: String, media: RowMedia? = null) = Workout(
            id = id, name = id, rows = listOf(WorkoutRow(id = "row-$id", name = "Squat", media = media)), createdAt = 0, updatedAt = 0,
        )
        repo.saveWorkout(workout("a", RowMedia("a.jpg", MediaKind.IMAGE)), now = 0)
        repo.saveWorkout(workout("b"), now = 0)
        repo.saveWorkout(workout("c", RowMedia("c.jpg", MediaKind.IMAGE)), now = 0)
        repo.saveWorkout(workout("d"), now = 0)
        val entry = LogEntry(
            id = "s1", workoutId = "a", workoutName = "a", startedAt = 1_000, zoneId = "UTC", totalSteps = 1, rounds = 1, rowCount = 1,
            status = SessionStatus.COMPLETED, notes = "kept",
        )
        repo.upsertLog(entry)
        repo.flush()
        listOf("a.jpg", "a.thumb.jpg", "c.jpg", "c.thumb.jpg").forEach { File(dir, "media/$it").writeText(it) }

        repo.deleteWorkouts(setOf(sample, "a", "d", "no-such-workout"))
        repo.flush()
        assertEquals(listOf("b", "c"), repo.workouts.value.map { it.id })
        assertEquals(setOf("c.jpg", "c.thumb.jpg"), File(dir, "media").listFiles()!!.filter { it.isFile }.map { it.name }.toSet())

        val again = Repository(dir)
        again.load(now = 0)
        assertEquals(listOf("b", "c"), again.workouts.value.map { it.id })
        assertEquals(listOf(entry), again.log.value)

        again.deleteWorkouts(emptySet())
        assertEquals(listOf("b", "c"), again.workouts.value.map { it.id })
        again.deleteWorkouts(setOf("b", "c"))
        again.flush()
        // An empty list stays empty: the sample workout is only for a first start.
        assertTrue(Repository(dir).apply { load(now = 0) }.workouts.value.isEmpty())
    }
}
