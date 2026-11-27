package com.exertrack.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Session details (timeline + exercise notes) on disk, and the guarantees that keep old history intact. */
class RepositoryDetailsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val pushUps = StepRef(round = 1, rowId = "a", rowName = "Push-ups", rowNumber = 1)
    private val pushUpsRound2 = pushUps.copy(round = 2)

    private fun segment(kind: SegmentKind, ref: StepRef, start: Long, ended: Boolean = true) = Segment(
        kind = kind, step = ref.rowNumber - 1, ref = ref, startedAt = start, endedAt = if (ended) start + 1_000 else null,
        plannedMs = 1_000, activeMs = 1_000, endedBy = if (ended) SegmentEnd.TIMER else null,
    )

    private fun entry(id: String) = LogEntry(
        id = id, workoutId = "w", workoutName = "W", startedAt = 1_000, zoneId = "UTC", totalSteps = 2, rounds = 2, rowCount = 1,
    )

    private fun detailsFiles(dir: File): List<String> = File(dir, "details").listFiles()?.map { it.name }?.sorted() ?: emptyList()

    @Test
    fun `timeline writes keep the notes and both survive a restart`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.saveTimeline("s1", listOf(segment(SegmentKind.EXERCISE, pushUps, 10, ended = false)), savedAt = 500)
        repo.updateStepNote("s1", pushUps, "  25 lb, felt heavy  ", now = 600)
        repo.updateStepNote("s1", pushUpsRound2, "lighter", now = 700)
        repo.saveTimeline("s1", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 900)
        repo.flush()

        val again = Repository(dir)
        again.load(now = 0)
        assertNull(again.details.value["s1"]) // loaded on demand
        val d = again.findDetails("s1")!!
        assertEquals(1, d.segments.size)
        assertEquals(SegmentEnd.TIMER, d.segments.single().endedBy)
        assertEquals(900L, d.savedAt)
        assertEquals("25 lb, felt heavy", d.note(pushUps.key)?.text)
        assertEquals("lighter", d.note(pushUpsRound2.key)?.text)
        assertEquals(listOf(pushUps, pushUpsRound2), d.exerciseSteps())
        assertNotNull(again.details.value["s1"])
    }

    @Test
    fun `a blank note removes it and a changed note replaces it`() {
        val repo = Repository(temp.newFolder())
        repo.load(now = 0)
        repo.updateStepNote("s1", pushUps, "first", now = 1)
        repo.updateStepNote("s1", pushUps, "second", now = 2)
        assertEquals(listOf("second"), repo.findDetails("s1")!!.notes.map { it.text })
        repo.updateStepNote("s1", pushUps, "   ", now = 3)
        assertTrue(repo.findDetails("s1")!!.notes.isEmpty())
    }

    @Test
    fun `a note written after a restart keeps the timeline already on disk`() {
        val dir = temp.newFolder()
        Repository(dir).apply {
            load(now = 0)
            saveTimeline("s1", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 50)
            flush()
        }
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.updateStepNote("s1", pushUps, "note", now = 60)
        repo.flush()
        val d = Repository(dir).apply { load(now = 0) }.findDetails("s1")!!
        assertEquals(1, d.segments.size)
        assertEquals("note", d.note(pushUps.key)?.text)
    }

    @Test
    fun `deleting a log entry deletes its details file`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.upsertLog(entry("s1"))
        repo.saveTimeline("s1", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 50)
        repo.flush()
        assertEquals(listOf("s1.json"), detailsFiles(dir))
        repo.deleteLog("s1")
        repo.flush()
        assertTrue(detailsFiles(dir).isEmpty())
        assertNull(repo.findDetails("s1"))
    }

    @Test
    fun `a session id that is not a plain id cannot escape the details folder`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.updateStepNote("../../evil", pushUps, "x", now = 1)
        repo.flush()
        val files = detailsFiles(dir)
        assertEquals(1, files.size)
        assertTrue(files.single().startsWith("h"))
        assertFalse(File(dir.parentFile, "evil.json").exists())
        assertEquals("x", Repository(dir).apply { load(now = 0) }.findDetails("../../evil")?.note(pushUps.key)?.text)
    }

    @Test
    fun `restoring keeps local details the backup lacks, writes the backup's and drops orphans`() {
        val dir = temp.newFolder()
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.saveTimeline("kept", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 1)
        repo.saveTimeline("orphan", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 1)
        repo.saveTimeline("replaced", listOf(segment(SegmentKind.EXERCISE, pushUps, 10)), savedAt = 1)
        repo.flush()

        val fromBackup = SessionDetails("replaced", segments = listOf(segment(SegmentKind.REST, pushUps, 99)), savedAt = 2)
        val ignored = SessionDetails("not-in-log", savedAt = 3)
        repo.replaceAll(
            repo.workouts.value, listOf(entry("kept"), entry("replaced")), Settings(),
            details = listOf(fromBackup, ignored),
        )
        repo.flush()
        assertEquals(listOf("kept.json", "replaced.json"), detailsFiles(dir))
        val again = Repository(dir).apply { load(now = 0) }
        assertEquals(SegmentKind.EXERCISE, again.findDetails("kept")!!.segments.single().kind)
        assertEquals(SegmentKind.REST, again.findDetails("replaced")!!.segments.single().kind)
        assertNull(again.findDetails("orphan"))
    }

    @Test
    fun `a log written by earlier versions loads unchanged and is never rewritten by details`() {
        val dir = temp.newFolder()
        val old = """
            {
              "schemaVersion": 1,
              "entries": [
                {
                  "id": "s-old",
                  "workoutId": "w1",
                  "workoutName": "lifts",
                  "startedAt": 1790000000000,
                  "finishedAt": 1790001800000,
                  "zoneId": "America/Chicago",
                  "elapsedSec": 1800,
                  "pausedSec": 60,
                  "completedSteps": 32,
                  "totalSteps": 32,
                  "rounds": 2,
                  "rowCount": 16,
                  "status": "COMPLETED",
                  "notes": "good day"
                },
                {
                  "id": "s-older",
                  "workoutId": "w2",
                  "workoutName": "frc",
                  "startedAt": 1789000000000,
                  "finishedAt": null,
                  "zoneId": "America/Chicago",
                  "elapsedSec": 300,
                  "pausedSec": 0,
                  "completedSteps": 3,
                  "totalSteps": 10,
                  "rounds": 1,
                  "rowCount": 10,
                  "status": "INTERRUPTED",
                  "notes": ""
                }
              ]
            }
        """.trimIndent()
        File(dir, "log.json").writeText(old)
        val repo = Repository(dir)
        repo.load(now = 0)
        assertEquals(
            listOf(
                LogEntry(
                    id = "s-old", workoutId = "w1", workoutName = "lifts", startedAt = 1790000000000, finishedAt = 1790001800000,
                    zoneId = "America/Chicago", elapsedSec = 1800, pausedSec = 60, completedSteps = 32, totalSteps = 32,
                    rounds = 2, rowCount = 16, status = SessionStatus.COMPLETED, notes = "good day",
                ),
                LogEntry(
                    id = "s-older", workoutId = "w2", workoutName = "frc", startedAt = 1789000000000, finishedAt = null,
                    zoneId = "America/Chicago", elapsedSec = 300, pausedSec = 0, completedSteps = 3, totalSteps = 10,
                    rounds = 1, rowCount = 10, status = SessionStatus.INTERRUPTED, notes = "",
                ),
            ),
            repo.log.value,
        )
        assertNull(repo.findDetails("s-old")) // no timeline for old sessions
        assertTrue(repo.unreadableCopies.isEmpty())
        repo.updateStepNote("s-new", pushUps, "note", now = 1)
        repo.flush()
        assertEquals(old, File(dir, "log.json").readText())
    }

    @Test
    fun `a log file that cannot be read is copied aside before anything overwrites it`() {
        val dir = temp.newFolder()
        val broken = "{ \"schemaVersion\": 1, \"entries\": [ {\"id\": \"s1\" "
        File(dir, "log.json").writeText(broken)
        val repo = Repository(dir)
        repo.load(now = 0)
        assertTrue(repo.log.value.isEmpty())
        repo.upsertLog(entry("s2"))
        repo.flush()
        val copies = dir.listFiles()!!.filter { it.name.startsWith("log.unreadable-") }
        assertEquals(1, copies.size)
        assertEquals(broken, copies.single().readText())
        assertEquals(listOf(copies.single().name), repo.unreadableCopies)
    }

    @Test
    fun `a log with one unreadable entry keeps the rest and a copy of the whole file`() {
        val dir = temp.newFolder()
        val text = """{"schemaVersion":1,"entries":[42,{"id":"s1","workoutId":"w","workoutName":"W","startedAt":5,"zoneId":"UTC","totalSteps":1,"status":"COMPLETED"}]}"""
        File(dir, "log.json").writeText(text)
        val repo = Repository(dir)
        repo.load(now = 0)
        assertEquals(listOf("s1"), repo.log.value.map { it.id })
        val copies = dir.listFiles()!!.filter { it.name.startsWith("log.unreadable-") }
        assertEquals(text, copies.single().readText())
    }

    @Test
    fun `a workouts file that cannot be read is copied aside`() {
        val dir = temp.newFolder()
        File(dir, "workouts.json").writeText("not json at all")
        val repo = Repository(dir)
        repo.load(now = 0)
        repo.flush()
        val copies = dir.listFiles()!!.filter { it.name.startsWith("workouts.unreadable-") }
        assertEquals("not json at all", copies.single().readText())
    }

    @Test
    fun `a details file that cannot be read is copied aside and not lost to the next note`() {
        val dir = temp.newFolder()
        File(dir, "details").mkdirs()
        File(dir, "details/s1.json").writeText("garbage")
        val repo = Repository(dir)
        repo.load(now = 0)
        assertNull(repo.findDetails("s1"))
        repo.updateStepNote("s1", pushUps, "note", now = 1)
        repo.flush()
        val copies = File(dir, "details").listFiles()!!.filter { it.name.startsWith("s1.unreadable-") }
        assertEquals("garbage", copies.single().readText())
    }
}
