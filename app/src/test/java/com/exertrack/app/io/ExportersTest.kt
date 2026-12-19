package com.exertrack.app.io

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentEnd
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.data.StepNote
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class ExportersTest {

    private val zone = "America/Chicago"

    private val expectedLogHeader =
        "date,start_time,end_time,elapsed_min,paused_min,active_min,workout,completed,total,rounds,status,notes,session_id,workout_id"

    private val expectedDetailHeader =
        "date,workout,session_start,time,since_start,round,exercise_no,exercise,segment,planned_sec,actual_sec,paused_sec,ended_by,note,session_id"

    // ---- fixtures ----

    private fun epochMs(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun completedEntry(notes: String = "Solid session"): LogEntry {
        val started = epochMs(2026, 9, 14, 6, 30)
        return LogEntry(
            id = "sess-1",
            workoutId = "wk-1",
            workoutName = "Morning circuit",
            startedAt = started,
            finishedAt = started + 1470 * 1000L,
            zoneId = zone,
            elapsedSec = 1470,
            pausedSec = 90,
            completedSteps = 14,
            totalSteps = 14,
            rounds = 2,
            rowCount = 7,
            status = SessionStatus.COMPLETED,
            notes = notes,
        )
    }

    private fun inProgressEntry(): LogEntry = LogEntry(
        id = "sess-2",
        workoutId = "wk-1",
        workoutName = "Morning circuit",
        startedAt = epochMs(2026, 9, 14, 8, 0),
        finishedAt = null,
        zoneId = zone,
        elapsedSec = 0,
        pausedSec = 0,
        completedSteps = 3,
        totalSteps = 14,
        rounds = 2,
        rowCount = 7,
        status = SessionStatus.IN_PROGRESS,
        notes = "",
    )

    private fun sampleWorkout(): Workout = Workout(
        id = "wk-1",
        name = "Morning circuit",
        rows = listOf(
            WorkoutRow(name = "Jumping jacks", durationSec = 40, notes = "Warm-up pace"),
            WorkoutRow.rest(15),
            WorkoutRow(name = "Push-ups", durationSec = null, notes = "10 reps"),
            WorkoutRow.rest(null, notes = "Shake it out"),
            WorkoutRow(name = "Plank, side", durationSec = 30, notes = "Say \"hold\"\nthen switch"),
            WorkoutRow.rest(60),
        ),
        rounds = 2,
        leadInSec = 3,
        createdAt = 0L,
        updatedAt = 0L,
    )

    private val jacks1 = StepRef(round = 1, rowId = "r1", rowName = "Jumping jacks", rowNumber = 1)
    private val pushUps1 = StepRef(round = 1, rowId = "r2", rowName = "Push-ups, wide", rowNumber = 2)
    private val jacks2 = StepRef(round = 2, rowId = "r1", rowName = "Jumping jacks", rowNumber = 1)
    private val plank2 = StepRef(round = 2, rowId = "r3", rowName = "Plank", rowNumber = 3)

    private fun segment(
        kind: SegmentKind,
        ref: StepRef,
        start: Long,
        end: Long?,
        planned: Long?,
        active: Long,
        paused: Long = 0L,
        endedBy: SegmentEnd?,
    ) = Segment(kind, step = 0, ref = ref, startedAt = start, endedAt = end, plannedMs = planned, activeMs = active, pausedMs = paused, endedBy = endedBy)

    /**
     * The completed session: jumping jacks run twice in round 1 (Back after a pause), an untimed
     * push-up set, a long wait, round 2 cut short, and a note on an exercise that never ran. It
     * ran before rests were rows, so its rest and wait belong to the exercise after them.
     */
    private fun completedDetails(): SessionDetails {
        val t = completedEntry().startedAt
        val pause = segment(SegmentKind.PAUSE, jacks1, t + 5_000, t + 12_000, null, 7_000, endedBy = SegmentEnd.RESUMED)
        return SessionDetails(
            sessionId = "sess-1",
            segments = listOf(
                segment(SegmentKind.LEAD_IN, jacks1, t, t + 3_000, 3_000, 3_000, endedBy = SegmentEnd.TIMER),
                segment(SegmentKind.EXERCISE, jacks1, t + 3_000, t + 15_000, 40_000, 5_000, paused = 7_000, endedBy = SegmentEnd.BACK),
                segment(SegmentKind.LEAD_IN, jacks1, t + 15_000, t + 18_000, 3_000, 3_000, endedBy = SegmentEnd.TIMER),
                segment(SegmentKind.EXERCISE, jacks1, t + 18_000, t + 58_000, 40_000, 40_000, endedBy = SegmentEnd.TIMER),
                segment(SegmentKind.REST, pushUps1, t + 58_000, t + 73_000, 15_000, 15_000, endedBy = SegmentEnd.TIMER),
                segment(SegmentKind.EXERCISE, pushUps1, t + 73_000, t + 385_250, null, 312_250, endedBy = SegmentEnd.DONE),
                segment(SegmentKind.WAIT, jacks2, t + 385_250, t + 3_723_000, null, 3_337_750, endedBy = SegmentEnd.TAP),
                segment(SegmentKind.EXERCISE, jacks2, t + 3_723_000, t + 3_763_000, 40_000, 39_940, endedBy = SegmentEnd.ENDED),
                // Out of start order on purpose: the export sorts by start time.
                pause,
            ),
            notes = listOf(
                StepNote(plank2, "Skipped: wrist", 1L),
                StepNote(pushUps1, "20 reps\nform broke", 2L),
                StepNote(jacks1, "Felt easy, \"light\"", 3L),
            ),
            savedAt = t + 3_763_000,
        )
    }

    /** The in-progress session: a clock that stepped back, an app-closed gap and a rest still running. */
    private fun inProgressDetails(): SessionDetails {
        val t = inProgressEntry().startedAt
        return SessionDetails(
            sessionId = "sess-2",
            segments = listOf(
                segment(SegmentKind.LEAD_IN, jacks1, t - 2_000, t + 1_000, 3_000, 3_000, endedBy = SegmentEnd.TIMER),
                segment(SegmentKind.EXERCISE, jacks1, t + 1_000, t + 20_000, 40_000, 19_000, endedBy = SegmentEnd.APP_CLOSED),
                segment(SegmentKind.APP_CLOSED, jacks1, t + 20_000, t + 620_000, null, 600_000, endedBy = SegmentEnd.REOPENED),
                segment(SegmentKind.REST, pushUps1, t + 620_000, null, 15_000, 4_000, endedBy = null),
            ),
            savedAt = t + 624_000,
        )
    }

    private fun bothDetails(): Map<String, SessionDetails> =
        mapOf("sess-1" to completedDetails(), "sess-2" to inProgressDetails())

    // ---- helpers ----

    /** Asserts the UTF-8 BOM and returns the text after it. */
    private fun textAfterBom(bytes: ByteArray): String {
        assertTrue(bytes.size >= 3)
        assertEquals(0xEF.toByte(), bytes[0])
        assertEquals(0xBB.toByte(), bytes[1])
        assertEquals(0xBF.toByte(), bytes[2])
        return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
    }

    private fun records(text: String): List<String> = text.split("\r\n").dropLast(1)

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val parts = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                parts[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        return parts
    }

    private fun parse(bytes: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    private fun Element.children(localName: String): List<Element> {
        val nodes = getElementsByTagName(localName)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Document.row(number: Int): Element {
        val nodes = getElementsByTagName("row")
        return (0 until nodes.length).map { nodes.item(it) as Element }.single { it.getAttribute("r") == number.toString() }
    }

    private fun Element.cell(ref: String): Element? = children("c").firstOrNull { it.getAttribute("r") == ref }

    /** The stored value of a number or date cell. */
    private fun Element.numberAt(ref: String): String = cell(ref)!!.children("v").single().textContent

    /** The text of an inline-string cell. */
    private fun Element.textAt(ref: String): String = cell(ref)!!.children("t").single().textContent

    // ---- log CSV ----

    @Test
    fun logCsvStartsWithBomAndUsesCrlfLineEndings() {
        val text = textAfterBom(Exporters.logCsv(listOf(completedEntry(), inProgressEntry())))
        assertTrue(text.endsWith("\r\n"))
        assertEquals(3, text.split("\r\n").size - 1)
        assertFalse("no bare line feeds", text.replace("\r\n", "").contains("\n"))
        assertFalse("no bare carriage returns", text.replace("\r\n", "").contains("\r"))
    }

    @Test
    fun logCsvHeaderListsColumnsInOrder() {
        val text = textAfterBom(Exporters.logCsv(emptyList()))
        assertEquals(expectedLogHeader + "\r\n", text)
        assertEquals(expectedLogHeader.split(","), Exporters.LOG_COLUMNS)
    }

    @Test
    fun logCsvFormatsACompletedEntry() {
        val lines = records(textAfterBom(Exporters.logCsv(listOf(completedEntry()))))
        assertEquals(2, lines.size)
        assertEquals(expectedLogHeader, lines[0])
        assertEquals("2026-09-14,06:30:00,06:54:30,24.5,1.5,23.0,Morning circuit,14,14,2,completed,Solid session,sess-1,wk-1", lines[1])
    }

    @Test
    fun logCsvLeavesEndTimeBlankForAnInProgressEntry() {
        val lines = records(textAfterBom(Exporters.logCsv(listOf(inProgressEntry()))))
        assertEquals("2026-09-14,08:00:00,,0.0,0.0,0.0,Morning circuit,3,14,2,in_progress,,sess-2,wk-1", lines[1])
    }

    @Test
    fun logCsvActiveMinutesNeverGoBelowZero() {
        val odd = completedEntry().copy(elapsedSec = 30, pausedSec = 90)
        val lines = records(textAfterBom(Exporters.logCsv(listOf(odd))))
        assertTrue(lines[1].contains(",0.5,1.5,0.0,Morning circuit,"))
    }

    @Test
    fun logCsvQuotesNotesContainingCommaQuoteAndNewline() {
        val note = "Felt good, \"strong\"\nsecond line"
        val text = textAfterBom(Exporters.logCsv(listOf(completedEntry(notes = note))))
        val expectedField = "\"Felt good, \"\"strong\"\"\nsecond line\""
        assertTrue(text.contains(",completed,$expectedField,sess-1,wk-1\r\n"))
        // the only bare line feed is the one inside the quoted field
        assertEquals(1, text.replace("\r\n", "").count { it == '\n' })
    }

    @Test
    fun logCsvUsesEachEntrysOwnZone() {
        val started = epochMs(2026, 9, 14, 6, 30)
        val tokyo = completedEntry().copy(zoneId = "Asia/Tokyo", startedAt = started, finishedAt = started + 60_000L)
        val lines = records(textAfterBom(Exporters.logCsv(listOf(tokyo))))
        assertTrue(lines[1].startsWith("2026-09-14,20:30:00,20:31:00,"))
    }

    // ---- workout CSV ----

    @Test
    fun workoutCsvFirstTwoLinesMatchTheImportLayout() {
        val lines = records(textAfterBom(Exporters.workoutCsv(sampleWorkout())))
        assertEquals("Exercise,Duration (s),Notes", lines[0])
        assertEquals("Jumping jacks,40,Warm-up pace", lines[1])
    }

    @Test
    fun workoutCsvWritesRestsAsRowsLeavesOpenEndedOnesBlankAndQuotesSpecialFields() {
        val lines = records(textAfterBom(Exporters.workoutCsv(sampleWorkout())))
        assertEquals(7, lines.size)
        assertEquals("Rest,15,", lines[2])
        assertEquals("Push-ups,,10 reps", lines[3])
        assertEquals("Rest,,Shake it out", lines[4])
        assertEquals("\"Plank, side\",30,\"Say \"\"hold\"\"\nthen switch\"", lines[5])
        assertEquals("Rest,60,", lines[6])
    }

    @Test
    fun workoutCsvImportsAsTheSameRows() {
        fun reimported(workout: Workout): List<WorkoutRow> {
            val sheet = SpreadsheetImport.readAll(Exporters.workoutCsv(workout), "Morning circuit.csv").single()
            val table = WorkoutTableParser.parse(sheet)
            assertTrue(table.hasHeader)
            assertFalse(table.hasTriggers)
            assertEquals(0, table.problemCount + table.warningCount)
            return table.rowsFor(1).map { it.copy(id = "") }
        }
        val workout = sampleWorkout()
        assertEquals(workout.rows.map { it.copy(id = "") }, reimported(workout))
        // Notes that are only numbers stay notes.
        val numbers = workout.copy(rows = listOf(WorkoutRow(name = "Squats", durationSec = 40, notes = "20"), WorkoutRow(name = "Dips", notes = "15")))
        assertEquals(numbers.rows.map { it.copy(id = "") }, reimported(numbers))
    }

    @Test
    fun workoutCsvOfAnEmptyWorkoutIsJustTheHeader() {
        val text = textAfterBom(Exporters.workoutCsv(sampleWorkout().copy(rows = emptyList())))
        assertEquals("Exercise,Duration (s),Notes\r\n", text)
    }

    // ---- CSV quoting ----

    @Test
    fun csvFieldQuotesOnlyWhenNeeded() {
        assertEquals("plain text", Exporters.csvField("plain text"))
        assertEquals("", Exporters.csvField(""))
        assertEquals("\"a,b\"", Exporters.csvField("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", Exporters.csvField("say \"hi\""))
        assertEquals("\"line1\r\nline2\"", Exporters.csvField("line1\r\nline2"))
        assertEquals("\"line1\nline2\"", Exporters.csvField("line1\nline2"))
    }

    // ---- details CSV ----

    @Test
    fun detailsCsvStartsWithBomHeaderAndCrlf() {
        val text = textAfterBom(Exporters.logDetailsCsv(emptyList(), emptyMap()))
        assertEquals(expectedDetailHeader + "\r\n", text)
        assertEquals(expectedDetailHeader.split(","), Exporters.DETAIL_COLUMNS)
    }

    @Test
    fun detailsCsvHasOneRowPerSegmentInStartOrderWithNotesOnTheLastExerciseRow() {
        val text = textAfterBom(Exporters.logDetailsCsv(listOf(completedEntry()), bothDetails()))
        val lines = records(text)
        val session = "2026-09-14,Morning circuit,06:30:00"
        assertEquals(
            listOf(
                expectedDetailHeader,
                "$session,06:30:00,0:00:00,1,1,Jumping jacks,Get ready,3.0,3.0,0.0,Time up,,sess-1",
                "$session,06:30:03,0:00:03,1,1,Jumping jacks,Exercise,40.0,5.0,7.0,Back,,sess-1",
                "$session,06:30:05,0:00:05,1,1,Jumping jacks,Paused,,7.0,,Resumed,,sess-1",
                "$session,06:30:15,0:00:15,1,1,Jumping jacks,Get ready,3.0,3.0,0.0,Time up,,sess-1",
                "$session,06:30:18,0:00:18,1,1,Jumping jacks,Exercise,40.0,40.0,0.0,Time up,\"Felt easy, \"\"light\"\"\",sess-1",
                "$session,06:30:58,0:00:58,1,2,\"Push-ups, wide\",Rest,15.0,15.0,0.0,Time up,,sess-1",
                "$session,06:31:13,0:01:13,1,2,\"Push-ups, wide\",Exercise,,312.3,0.0,Done,\"20 reps\nform broke\",sess-1",
                "$session,06:36:25,0:06:25,2,1,Jumping jacks,Waiting,,3337.8,0.0,Tapped,,sess-1",
                "$session,07:32:03,1:02:03,2,1,Jumping jacks,Exercise,40.0,39.9,0.0,Ended workout,,sess-1",
                "$session,,,2,3,Plank,Note,,,,,Skipped: wrist,sess-1",
            ),
            lines,
        )
        // the only bare line feed is the one inside the quoted note
        assertEquals(1, text.replace("\r\n", "").count { it == '\n' })
    }

    @Test
    fun detailsListARestUnderItsOwnNameWithoutAnExerciseNumber() {
        val t = completedEntry().startedAt
        val rest = StepRef(round = 2, rowId = "r9", rowName = "Rest", rowNumber = 0)
        val details = mapOf(
            "sess-1" to SessionDetails(
                sessionId = "sess-1",
                segments = listOf(
                    segment(SegmentKind.EXERCISE, jacks2, t, t + 40_000, 40_000, 40_000, endedBy = SegmentEnd.TIMER),
                    segment(SegmentKind.REST, rest, t + 40_000, t + 55_000, null, 15_000, endedBy = SegmentEnd.TAP),
                ),
            ),
        )
        val lines = records(textAfterBom(Exporters.logDetailsCsv(listOf(completedEntry()), details)))
        val session = "2026-09-14,Morning circuit,06:30:00"
        assertEquals("$session,06:30:00,0:00:00,2,1,Jumping jacks,Exercise,40.0,40.0,0.0,Time up,,sess-1", lines[1])
        assertEquals("$session,06:30:40,0:00:40,2,,Rest,Rest,,15.0,0.0,Tapped,,sess-1", lines[2])

        val sheet = parse(unzip(Exporters.logXlsx(listOf(completedEntry()), details)).getValue("xl/worksheets/sheet2.xml"))
        assertEquals("1", sheet.row(2).numberAt("G2"))
        assertNull(sheet.row(3).cell("G3"))
        assertEquals("Rest", sheet.row(3).textAt("H3"))
        assertEquals("Rest", sheet.row(3).textAt("I3"))
    }

    @Test
    fun detailsCsvClampsSinceStartAndLeavesOpenAndAppClosedFieldsBlank() {
        val lines = records(textAfterBom(Exporters.logDetailsCsv(listOf(inProgressEntry()), bothDetails())))
        val session = "2026-09-14,Morning circuit,08:00:00"
        assertEquals(
            listOf(
                expectedDetailHeader,
                "$session,07:59:58,0:00:00,1,1,Jumping jacks,Get ready,3.0,3.0,0.0,Time up,,sess-2",
                "$session,08:00:01,0:00:01,1,1,Jumping jacks,Exercise,40.0,19.0,0.0,App closed,,sess-2",
                "$session,08:00:20,0:00:20,1,1,Jumping jacks,App closed,,600.0,,Reopened,,sess-2",
                "$session,08:10:20,0:10:20,1,2,\"Push-ups, wide\",Rest,15.0,4.0,0.0,,,sess-2",
            ),
            lines,
        )
    }

    @Test
    fun detailsCsvFollowsTheEntryOrderAndSkipsEntriesWithoutDetails() {
        val old = completedEntry().copy(id = "sess-old")
        val empty = completedEntry().copy(id = "sess-empty")
        val details = bothDetails() + ("sess-empty" to SessionDetails("sess-empty")) +
            ("sess-elsewhere" to completedDetails().copy(sessionId = "sess-elsewhere"))
        val lines = records(textAfterBom(Exporters.logDetailsCsv(listOf(old, inProgressEntry(), empty, completedEntry()), details)))
        assertEquals(1 + 4 + 10, lines.size)
        assertEquals(List(4) { "sess-2" } + List(10) { "sess-1" }, lines.drop(1).map { it.substringAfterLast(',') })
    }

    @Test
    fun detailsCsvOfSessionsLoggedBeforeTimelinesIsJustTheHeader() {
        val text = textAfterBom(Exporters.logDetailsCsv(listOf(completedEntry(), inProgressEntry()), emptyMap()))
        assertEquals(expectedDetailHeader + "\r\n", text)
    }

    @Test
    fun detailsCsvKeepsTheGivenOrderOfSegmentsThatStartTogether() {
        val t = completedEntry().startedAt
        val details = SessionDetails(
            sessionId = "sess-1",
            segments = listOf(
                segment(SegmentKind.EXERCISE, jacks1, t + 1_000, t + 9_000, 40_000, 2_000, paused = 6_000, endedBy = SegmentEnd.SKIP),
                segment(SegmentKind.PAUSE, jacks1, t + 1_000, t + 7_000, null, 6_000, endedBy = SegmentEnd.RESUMED),
                segment(SegmentKind.LEAD_IN, jacks1, t, t + 1_000, 1_000, 1_000, endedBy = SegmentEnd.TIMER),
            ),
        )
        val lines = records(textAfterBom(Exporters.logDetailsCsv(listOf(completedEntry()), mapOf("sess-1" to details))))
        assertEquals(listOf("Get ready", "Exercise", "Paused"), lines.drop(1).map { it.split(',')[8] })
        assertEquals("Skipped", lines[2].split(',')[12])
    }

    @Test
    fun detailsCsvRoundsSecondsHalfUpToOneDecimal() {
        val t = completedEntry().startedAt
        val details = SessionDetails(
            sessionId = "sess-1",
            segments = listOf(
                segment(SegmentKind.EXERCISE, jacks1, t + 313_000, t + 400_000, 1_250, 1_249, paused = 50, endedBy = SegmentEnd.DONE),
            ),
        )
        val lines = records(textAfterBom(Exporters.logDetailsCsv(listOf(completedEntry()), mapOf("sess-1" to details))))
        assertEquals("2026-09-14,Morning circuit,06:30:00,06:35:13,0:05:13,1,1,Jumping jacks,Exercise,1.3,1.2,0.1,Done,,sess-1", lines[1])
    }

    // ---- log XLSX ----

    @Test
    fun logXlsxHasSessionsAndDetailsSheets() {
        val parts = unzip(Exporters.logXlsx(listOf(completedEntry()), emptyMap()))
        val workbook = parse(parts.getValue("xl/workbook.xml"))
        val sheets = workbook.getElementsByTagName("sheet")
        assertEquals(listOf("Sessions", "Details"), (0 until sheets.length).map { (sheets.item(it) as Element).getAttribute("name") })

        // Without details the Details sheet still opens, with just its header.
        val details = parse(parts.getValue("xl/worksheets/sheet2.xml"))
        assertEquals(1, details.getElementsByTagName("row").length)
        assertEquals(Exporters.DETAIL_COLUMNS, details.row(1).children("c").map { it.children("t").single().textContent })
    }

    @Test
    fun logXlsxSessionsSheetHasTheSameColumnsWithRealDateAndTimeCells() {
        val parts = unzip(Exporters.logXlsx(listOf(completedEntry(), inProgressEntry()), bothDetails()))
        val workbook = parse(parts.getValue("xl/workbook.xml"))
        assertEquals("Sessions", (workbook.getElementsByTagName("sheet").item(0) as Element).getAttribute("name"))

        val sheet = parse(parts.getValue("xl/worksheets/sheet1.xml"))
        val header = sheet.row(1).children("c")
        assertEquals(Exporters.LOG_COLUMNS, header.map { it.children("t").single().textContent })
        for (cell in header) assertEquals(XlsxWriter.STYLE_HEADER.toString(), cell.getAttribute("s"))

        val completed = sheet.row(2)
        val date = completed.cell("A2")!!
        assertEquals(XlsxWriter.STYLE_DATE.toString(), date.getAttribute("s"))
        assertEquals("46279", date.children("v").single().textContent)
        val start = completed.cell("B2")!!
        assertEquals(XlsxWriter.STYLE_TIME.toString(), start.getAttribute("s"))
        assertEquals(XlsxWriter.excelSerial(completedEntry().startedAt, zone), start.children("v").single().textContent.toDouble(), 1e-9)
        assertEquals(XlsxWriter.STYLE_TIME.toString(), completed.cell("C2")!!.getAttribute("s"))
        assertEquals("24.5", completed.cell("D2")!!.children("v").single().textContent)
        assertEquals("1.5", completed.cell("E2")!!.children("v").single().textContent)
        assertEquals("23", completed.cell("F2")!!.children("v").single().textContent)
        assertEquals("Morning circuit", completed.cell("G2")!!.children("t").single().textContent)
        assertEquals("14", completed.cell("H2")!!.children("v").single().textContent)
        assertEquals("14", completed.cell("I2")!!.children("v").single().textContent)
        assertEquals("2", completed.cell("J2")!!.children("v").single().textContent)
        assertEquals("completed", completed.cell("K2")!!.children("t").single().textContent)
        val notes = completed.cell("L2")!!
        assertEquals(XlsxWriter.STYLE_WRAP.toString(), notes.getAttribute("s"))
        assertEquals("Solid session", notes.children("t").single().textContent)
        assertEquals("sess-1", completed.cell("M2")!!.children("t").single().textContent)
        assertEquals("wk-1", completed.cell("N2")!!.children("t").single().textContent)

        val inProgress = sheet.row(3)
        assertNull("end_time is omitted while in progress", inProgress.cell("C3"))
        assertNull("empty notes are omitted", inProgress.cell("L3"))
        assertEquals("in_progress", inProgress.cell("K3")!!.children("t").single().textContent)

        assertEquals("A1:N3", (sheet.getElementsByTagName("autoFilter").item(0) as Element).getAttribute("ref"))
        assertEquals(14, sheet.getElementsByTagName("col").length)
    }

    @Test
    fun logXlsxDetailsSheetMatchesTheDetailsCsv() {
        val parts = unzip(Exporters.logXlsx(listOf(completedEntry(), inProgressEntry()), bothDetails()))
        val sheet = parse(parts.getValue("xl/worksheets/sheet2.xml"))
        val header = sheet.row(1).children("c")
        assertEquals(Exporters.DETAIL_COLUMNS, header.map { it.children("t").single().textContent })
        for (cell in header) assertEquals(XlsxWriter.STYLE_HEADER.toString(), cell.getAttribute("s"))

        // First row: the get-ready of round 1.
        val first = sheet.row(2)
        assertEquals(XlsxWriter.STYLE_DATE.toString(), first.cell("A2")!!.getAttribute("s"))
        assertEquals("46279", first.numberAt("A2"))
        assertEquals("Morning circuit", first.textAt("B2"))
        assertEquals(XlsxWriter.STYLE_TIME.toString(), first.cell("C2")!!.getAttribute("s"))
        assertEquals(XlsxWriter.excelSerial(completedEntry().startedAt, zone), first.numberAt("C2").toDouble(), 1e-9)
        assertEquals(XlsxWriter.STYLE_TIME.toString(), first.cell("D2")!!.getAttribute("s"))
        assertEquals("0:00:00", first.textAt("E2"))
        assertEquals("1", first.numberAt("F2"))
        assertEquals("1", first.numberAt("G2"))
        assertEquals("Jumping jacks", first.textAt("H2"))
        assertEquals("Get ready", first.textAt("I2"))
        assertEquals("3", first.numberAt("J2"))
        assertEquals("3", first.numberAt("K2"))
        assertEquals("0", first.numberAt("L2"))
        assertEquals("Time up", first.textAt("M2"))
        assertNull("no note on a get-ready row", first.cell("N2"))
        assertEquals("sess-1", first.textAt("O2"))

        // A pause: no planned length and no paused time of its own.
        val pause = sheet.row(4)
        assertEquals("Paused", pause.textAt("I4"))
        assertNull(pause.cell("J4"))
        assertEquals("7", pause.numberAt("K4"))
        assertNull(pause.cell("L4"))

        // The note sits on the second run of the exercise, wrapped.
        assertNull(sheet.row(3).cell("N3"))
        val note = sheet.row(6).cell("N6")!!
        assertEquals(XlsxWriter.STYLE_WRAP.toString(), note.getAttribute("s"))
        assertEquals("Felt easy, \"light\"", note.children("t").single().textContent)

        // The untimed push-ups: blank planned, actual rounded to one decimal.
        val untimed = sheet.row(8)
        assertNull(untimed.cell("J8"))
        assertEquals("312.3", untimed.numberAt("K8"))
        assertEquals("Done", untimed.textAt("M8"))

        // A later segment keeps its own time of day.
        val late = sheet.row(10)
        assertEquals(XlsxWriter.excelSerial(completedEntry().startedAt + 3_723_000, zone), late.numberAt("D10").toDouble(), 1e-9)
        assertEquals("1:02:03", late.textAt("E10"))

        // The note on an exercise that never ran.
        val orphan = sheet.row(11)
        for (ref in listOf("D11", "E11", "J11", "K11", "L11", "M11")) assertNull(ref, orphan.cell(ref))
        assertEquals("2", orphan.numberAt("F11"))
        assertEquals("3", orphan.numberAt("G11"))
        assertEquals("Plank", orphan.textAt("H11"))
        assertEquals("Note", orphan.textAt("I11"))
        assertEquals("Skipped: wrist", orphan.textAt("N11"))

        // The in-progress session follows; its running rest has no end yet.
        val open = sheet.row(15)
        assertEquals("Rest", open.textAt("I15"))
        assertNull(open.cell("M15"))
        assertEquals("sess-2", open.textAt("O15"))

        assertEquals("A1:O15", (sheet.getElementsByTagName("autoFilter").item(0) as Element).getAttribute("ref"))
        assertEquals(15, sheet.getElementsByTagName("col").length)
    }
}
