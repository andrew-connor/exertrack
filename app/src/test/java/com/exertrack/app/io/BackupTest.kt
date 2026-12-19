package com.exertrack.app.io

import com.exertrack.app.data.Json
import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.MediaKind
import com.exertrack.app.data.RowMedia
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentEnd
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.data.Settings
import com.exertrack.app.data.StepNote
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.VibrationMode
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val video = RowMedia("abc.mp4", MediaKind.VIDEO)
    private val photo = RowMedia("def.jpg", MediaKind.IMAGE)
    private val pending = RowMedia("pending/ghi.jpg", MediaKind.IMAGE)
    private val missing = RowMedia("nowhere.jpg", MediaKind.IMAGE)

    private val workouts = listOf(
        Workout(
            id = "w1",
            name = "Legs",
            notes = "Warm up first",
            rounds = 2,
            leadInSec = 5,
            createdAt = 10L,
            updatedAt = 20L,
            rows = listOf(
                WorkoutRow(id = "r1", name = "Squats", durationSec = 40, notes = "Deep", media = video),
                WorkoutRow.rest(15, id = "r1b"),
                WorkoutRow(id = "r2", name = "Plank"),
                WorkoutRow.rest(null, notes = "Breathe", id = "r2b"),
                WorkoutRow(id = "r3", name = "Lunges", durationSec = 30, media = photo),
                // The same file attached twice must be written once.
                WorkoutRow(id = "r4", name = "Lunges again", durationSec = 30, media = photo),
            ),
        ),
        Workout(
            id = "w2",
            name = "Core",
            createdAt = 30L,
            updatedAt = 40L,
            rows = listOf(
                WorkoutRow(id = "r5", name = "Crunches", durationSec = 45, media = pending),
                WorkoutRow(id = "r6", name = "Bridge", durationSec = 45, media = missing),
            ),
        ),
    )

    private val log = listOf(
        LogEntry(
            id = "s1",
            workoutId = "w1",
            workoutName = "Legs",
            startedAt = 1_000L,
            finishedAt = 2_000L,
            zoneId = "America/Chicago",
            elapsedSec = 600,
            pausedSec = 30,
            completedSteps = 8,
            totalSteps = 8,
            rounds = 2,
            rowCount = 4,
            status = SessionStatus.COMPLETED,
            notes = "Good one",
        ),
    )

    private val settings = Settings(
        speechEnabled = false,
        duckOtherAudio = false,
        vibrationMode = VibrationMode.ALWAYS,
        chimesMuted = true,
        keepScreenOn = false,
        warningTicks = false,
    )

    private val exportedAt = 123_456L

    private val squats = StepRef(round = 1, rowId = "r1", rowName = "Squats", rowNumber = 1)

    private val exercise = Segment(
        kind = SegmentKind.EXERCISE,
        step = 0,
        ref = squats,
        startedAt = 4_000L,
        endedAt = 51_000L,
        plannedMs = 40_000L,
        activeMs = 40_000L,
        pausedMs = 7_000L,
        endedBy = SegmentEnd.TIMER,
    )

    private val details = listOf(
        SessionDetails(
            sessionId = "s1",
            segments = listOf(
                Segment(SegmentKind.LEAD_IN, 0, squats, 1_000L, 4_000L, 3_000L, 3_000L, 0L, SegmentEnd.TIMER),
                exercise,
                Segment(SegmentKind.PAUSE, 0, squats, 10_000L, 17_000L, null, 7_000L, 0L, SegmentEnd.RESUMED),
                // Still open when the backup was made.
                Segment(SegmentKind.REST, 1, StepRef(1, "r2", "Plank", 2), 51_000L, null, 15_000L, 2_000L, 0L, null),
            ),
            notes = listOf(StepNote(squats, "Knees, \"ok\"\nnext time deeper", 60_000L)),
            savedAt = 53_000L,
        ),
    )

    private fun mediaDirWithFiles(): File {
        val dir = temp.newFolder("media")
        File(dir, "abc.mp4").writeBytes("video bytes".toByteArray())
        File(dir, "abc.thumb.jpg").writeBytes("video preview".toByteArray())
        File(dir, "def.jpg").writeBytes("photo bytes".toByteArray())
        File(dir, "def.thumb.jpg").writeBytes("photo preview".toByteArray())
        // Not referenced by any row: must never end up in a backup.
        File(dir, "orphan.jpg").writeBytes("orphan".toByteArray())
        File(dir, "pending").mkdirs()
        File(dir, "pending/ghi.jpg").writeBytes("pending".toByteArray())
        return dir
    }

    private fun zipBytes(mediaDir: File = mediaDirWithFiles()): ByteArray {
        val out = ByteArrayOutputStream()
        Backup.writeZip(out, workouts, log, settings, exportedAt, mediaDir)
        return out.toByteArray()
    }

    private fun entries(bytes: ByteArray): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                result[entry.name] = zip.readBytes()
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return result
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun assertSameData(data: Backup.Data) {
        assertEquals(workouts.map { it.id }, data.workouts.map { it.id })
        assertEquals(workouts.map { it.name }, data.workouts.map { it.name })
        assertEquals(workouts.map { it.notes }, data.workouts.map { it.notes })
        assertEquals(workouts.map { it.rows }, data.workouts.map { it.rows })
        assertEquals(log.map { it.id }, data.log.map { it.id })
        assertEquals(log[0].notes, data.log[0].notes)
        assertEquals(settings, data.settings)
        assertEquals(exportedAt, data.exportedAt)
    }

    // ---- writing ----

    @Test
    fun `writeZip holds the json plus every referenced media file once`() {
        val bytes = zipBytes()
        assertTrue(Backup.isZip(bytes))
        val entries = entries(bytes)
        assertEquals(
            listOf("backup.json", "media/abc.mp4", "media/abc.thumb.jpg", "media/def.jpg", "media/def.thumb.jpg"),
            entries.keys.toList(),
        )
        assertEquals("video bytes", String(entries.getValue("media/abc.mp4"), StandardCharsets.UTF_8))
        assertEquals("photo preview", String(entries.getValue("media/def.thumb.jpg"), StandardCharsets.UTF_8))
        val json = String(entries.getValue("backup.json"), StandardCharsets.UTF_8)
        assertEquals(Backup.toJson(workouts, log, settings, exportedAt), json)
    }

    @Test
    fun `writeZip leaves the caller's stream open`() {
        var closed = false
        val out = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        Backup.writeZip(out, workouts, log, settings, exportedAt, mediaDirWithFiles())
        assertFalse(closed)
        assertTrue(Backup.isZip(out.toByteArray()))
    }

    @Test
    fun `writeZip with no media directory still produces a readable backup`() {
        val bytes = zipBytes(File(temp.root, "does-not-exist"))
        assertEquals(listOf("backup.json"), entries(bytes).keys.toList())
        assertSameData(Backup.readZipJson(ByteArrayInputStream(bytes)))
    }

    // ---- reading ----

    @Test
    fun `readZipJson returns the same workouts log and settings`() {
        val data = Backup.readZipJson(ByteArrayInputStream(zipBytes()))
        assertSameData(data)
        assertTrue(data.zipped)
    }

    @Test
    fun `readZipJson finds the json after media entries`() {
        val json = Backup.toJson(workouts, log, settings, exportedAt).toByteArray(StandardCharsets.UTF_8)
        val bytes = buildZip("media/abc.mp4" to "video".toByteArray(), "backup.json" to json)
        assertSameData(Backup.readZipJson(ByteArrayInputStream(bytes)))
    }

    @Test
    fun `zip without backup json is rejected`() {
        val bytes = buildZip("media/abc.mp4" to "video".toByteArray(), "readme.txt" to "hi".toByteArray())
        try {
            Backup.readZipJson(ByteArrayInputStream(bytes))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("Not an Exertrack backup", e.message)
        }
    }

    @Test
    fun `isZip recognises only the zip signature`() {
        assertTrue(Backup.isZip(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)))
        assertFalse(Backup.isZip("{\"app\":\"Exertrack\"}".toByteArray()))
        assertFalse(Backup.isZip(byteArrayOf(0x50, 0x4B)))
        assertFalse(Backup.isZip(ByteArray(0)))
    }

    @Test
    fun `readAny handles a zip and plain json`() {
        val zip = zipBytes()
        val fromZip = Backup.readAny { ByteArrayInputStream(zip) }
        assertSameData(fromZip)
        assertTrue(fromZip.zipped)

        val json = Backup.toJson(workouts, log, settings, exportedAt).toByteArray(StandardCharsets.UTF_8)
        val fromJson = Backup.readAny { ByteArrayInputStream(json) }
        assertSameData(fromJson)
        assertFalse(fromJson.zipped)
    }

    @Test
    fun `readAny closes the stream it opened`() {
        var closed = false
        val json = Backup.toJson(workouts, log, settings, exportedAt).toByteArray(StandardCharsets.UTF_8)
        Backup.readAny {
            object : ByteArrayInputStream(json) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        }
        assertTrue(closed)
    }

    @Test
    fun `readAny rejects content that is neither`() {
        try {
            Backup.readAny { ByteArrayInputStream("hello".toByteArray()) }
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // ---- extracting ----

    @Test
    fun `extractZipMedia writes exactly the referenced files`() {
        val bytes = zipBytes()
        val target = temp.newFolder("restored")
        val count = Backup.extractZipMedia(ByteArrayInputStream(bytes), target)
        assertEquals(4, count)
        assertEquals(
            setOf("abc.mp4", "abc.thumb.jpg", "def.jpg", "def.thumb.jpg"),
            target.listFiles()!!.map { it.name }.toSet(),
        )
        assertEquals("video bytes", File(target, "abc.mp4").readText())
        assertEquals("photo bytes", File(target, "def.jpg").readText())
        assertNull(File(target, "orphan.jpg").takeIf { it.exists() })
    }

    @Test
    fun `extractZipMedia overwrites an existing file and creates the directory`() {
        val target = File(temp.root, "fresh/media")
        val bytes = buildZip("media/abc.mp4" to "new".toByteArray())
        assertEquals(1, Backup.extractZipMedia(ByteArrayInputStream(bytes), target))
        assertEquals("new", File(target, "abc.mp4").readText())
        assertEquals(1, Backup.extractZipMedia(ByteArrayInputStream(buildZip("media/abc.mp4" to "newer".toByteArray())), target))
        assertEquals("newer", File(target, "abc.mp4").readText())
        assertEquals(listOf("abc.mp4"), target.listFiles()!!.map { it.name })
    }

    @Test
    fun `extractZipMedia rejects traversal and nested entries`() {
        val target = temp.newFolder("guarded")
        val bytes = buildZip(
            "media/../evil" to "bad".toByteArray(),
            "media/sub/nested.jpg" to "bad".toByteArray(),
            "media/..\\evil2" to "bad".toByteArray(),
            "other/file.jpg" to "bad".toByteArray(),
            "backup.json" to "{}".toByteArray(),
            "media/ok.jpg" to "good".toByteArray(),
        )
        val count = Backup.extractZipMedia(ByteArrayInputStream(bytes), target)
        assertEquals(1, count)
        assertEquals(listOf("ok.jpg"), target.listFiles()!!.map { it.name })
        assertFalse(File(temp.root, "evil").exists())
        assertFalse(File(target.parentFile, "evil").exists())
        assertFalse(File(target, "sub").exists())
    }

    // ---- session details ----

    @Test
    fun `details survive a zip round trip`() {
        val out = ByteArrayOutputStream()
        Backup.writeZip(out, workouts, log, settings, exportedAt, mediaDirWithFiles(), details)
        val bytes = out.toByteArray()
        val json = String(entries(bytes).getValue("backup.json"), StandardCharsets.UTF_8)
        assertEquals(Backup.toJson(workouts, log, settings, exportedAt, details), json)

        val data = Backup.readZipJson(ByteArrayInputStream(bytes))
        assertSameData(data)
        assertEquals(details, data.details)
        assertEquals(details, Backup.readAny { ByteArrayInputStream(bytes) }.details)
    }

    @Test
    fun `details survive a plain json round trip`() {
        val json = Backup.toJson(workouts, log, settings, exportedAt, details).toByteArray(StandardCharsets.UTF_8)
        val data = Backup.readAny { ByteArrayInputStream(json) }
        assertSameData(data)
        assertEquals(details, data.details)
    }

    @Test
    fun `a backup without details parses as before with no details`() {
        val o = JSONObject(Backup.toJson(workouts, log, settings, exportedAt, details))
        o.remove("details")
        val data = Backup.parse(o.toString())
        assertSameData(data)
        assertEquals(log, data.log)
        assertTrue(data.details.isEmpty())

        // A backup written before session details existed, as an earlier version wrote it.
        val old = """
            {
              "app": "Exertrack",
              "schemaVersion": 1,
              "orderVersion": 1,
              "exportedAt": 99,
              "workouts": [{"id": "w9", "name": "Old", "rows": [{"id": "r9", "name": "Burpees", "durationSec": 30}]}],
              "log": [{"id": "s9", "workoutId": "w9", "workoutName": "Old", "startedAt": 5000, "finishedAt": 65000,
                       "zoneId": "UTC", "elapsedSec": 60, "pausedSec": 0, "completedSteps": 1, "totalSteps": 1,
                       "rounds": 1, "rowCount": 1, "status": "COMPLETED", "notes": "Hard"}],
              "settings": {"speechEnabled": false}
            }
        """.trimIndent()
        val oldData = Backup.parse(old)
        assertEquals(listOf("w9"), oldData.workouts.map { it.id })
        assertEquals(listOf("s9"), oldData.log.map { it.id })
        assertEquals("Hard", oldData.log[0].notes)
        assertEquals(60, oldData.log[0].elapsedSec)
        assertFalse(oldData.settings.speechEnabled)
        assertTrue(oldData.details.isEmpty())
    }

    @Test
    fun `triggers in a backup from before rests were rows become rests`() {
        val old = """
            {
              "app": "Exertrack", "schemaVersion": 1, "orderVersion": 1, "exportedAt": 99,
              "workouts": [{"id": "w9", "name": "Old", "rounds": 1, "rows": [
                {"id": "a", "name": "Burpees", "durationSec": 30, "triggerSec": 20, "notes": "Low"},
                {"id": "b", "name": "Rows", "durationSec": 30, "triggerSec": 1, "notes": ""},
                {"id": "c", "name": "Squats", "durationSec": null, "triggerSec": null, "notes": ""},
                {"id": "d", "name": "Dips", "durationSec": 30, "triggerSec": null, "notes": ""}
              ]}],
              "log": []
            }
        """.trimIndent()
        val rows = Backup.parse(old).workouts.single().rows
        assertEquals(listOf("Burpees", "Rest", "Rows", "Squats", "Rest", "Dips"), rows.map { it.name })
        assertEquals(listOf(30, 20, 30, null, null, 30), rows.map { it.durationSec })
        assertEquals(listOf("a", "b", "c", "d"), rows.filter { !it.isRest }.map { it.id })
        assertEquals("Low", rows[0].notes)

        // What is written from it reads back as it is, without converting anything again.
        val again = Backup.parse(Backup.toJson(Backup.parse(old).workouts.map { it.copy(rows = rows) }, emptyList(), settings, exportedAt))
        assertEquals(rows, again.workouts.single().rows)
    }

    @Test
    fun `unreadable details entries are skipped and the rest kept`() {
        val o = JSONObject(Backup.toJson(workouts, log, settings, exportedAt, details))
        val arr = o.getJSONArray("details")
        arr.put(42)
        arr.put("not an object")
        arr.put(JSONObject.NULL)
        // No session id: nothing to attach it to.
        arr.put(JSONObject().put("segments", JSONArray()))
        // One unknown segment kind among good ones: only that segment is lost.
        arr.put(
            JSONObject()
                .put("sessionId", "s2")
                .put("savedAt", 7L)
                .put("segments", JSONArray().put(JSONObject().put("kind", "NOPE")).put(Json.segment(exercise)))
                .put("notes", "garbage"),
        )
        val data = Backup.parse(o.toString())
        assertSameData(data)
        assertEquals(listOf("s1", "s2"), data.details.map { it.sessionId })
        assertEquals(details[0], data.details[0])
        assertEquals(listOf(exercise), data.details[1].segments)
        assertTrue(data.details[1].notes.isEmpty())
    }

    @Test
    fun `a details value that is not an array is ignored`() {
        val o = JSONObject(Backup.toJson(workouts, log, settings, exportedAt)).put("details", "oops")
        val data = Backup.parse(o.toString())
        assertSameData(data)
        assertTrue(data.details.isEmpty())
    }
}
