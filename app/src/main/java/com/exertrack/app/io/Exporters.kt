package com.exertrack.app.io

import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.StepKey
import com.exertrack.app.data.StepNote
import com.exertrack.app.data.StepRef
import com.exertrack.app.data.Workout
import com.exertrack.app.ui.Format
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Builds the bytes for every export the app offers. */
object Exporters {
    const val MIME_CSV = "text/csv"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val MIME_JSON = "application/json"

    /** Header row of the sessions exports, in column order; shared by [logCsv] and [logSheet]. */
    val LOG_COLUMNS: List<String> = listOf(
        "date", "start_time", "end_time", "elapsed_min", "paused_min", "active_min", "workout",
        "completed", "total", "rounds", "status", "notes", "session_id", "workout_id",
    )

    /** Header row of the details exports (one row per timeline segment); shared by [logDetailsCsv] and [detailSheet]. */
    val DETAIL_COLUMNS: List<String> = listOf(
        "date", "workout", "session_start", "time", "since_start", "round", "exercise_no", "exercise",
        "segment", "planned_sec", "actual_sec", "paused_sec", "ended_by", "note", "session_id",
    )

    /** Header row of [workoutCsv], which is also the layout the importer expects. */
    val WORKOUT_COLUMNS: List<String> = listOf("Exercise", "Duration (s)", "Notes")

    private const val CRLF = "\r\n"
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    // Sheet names of the workbook logXlsx writes.
    private const val SESSIONS_SHEET = "Sessions"
    private const val DETAILS_SHEET = "Details"

    /** The segment column of a row that only carries a note (its exercise has no timeline segment). */
    private const val NOTE_SEGMENT = "Note"

    /** Widths in characters for the sessions sheet, one per [LOG_COLUMNS] entry. */
    private val LOG_COLUMN_WIDTHS = listOf(12.0, 11.0, 11.0, 12.0, 11.0, 11.0, 28.0, 11.0, 8.0, 8.0, 13.0, 48.0, 38.0, 38.0)

    /** Widths in characters for the details sheet, one per [DETAIL_COLUMNS] entry. */
    private val DETAIL_COLUMN_WIDTHS =
        listOf(12.0, 24.0, 14.0, 10.0, 12.0, 8.0, 13.0, 24.0, 14.0, 12.0, 11.0, 11.0, 17.0, 40.0, 38.0)

    /**
     * A workout in the import layout: header row `Exercise,Duration (s),Notes`, one row per
     * exercise or rest (named "Rest") in order, blank duration = until tapped, RFC 4180 quoting,
     * CRLF line endings, UTF-8 with BOM so Excel opens it correctly.
     */
    fun workoutCsv(workout: Workout): ByteArray {
        val sb = StringBuilder()
        appendCsvRecord(sb, WORKOUT_COLUMNS)
        for (row in workout.rows) {
            appendCsvRecord(sb, listOf(row.name, secondsOrBlank(row.durationSec), row.notes))
        }
        return csvBytes(sb)
    }

    /**
     * The sessions CSV, one row per log entry (UTF-8 with BOM, CRLF). Columns, in order:
     * date, start_time, end_time, elapsed_min, paused_min, active_min, workout, completed, total,
     * rounds, status, notes, session_id, workout_id. Times are local to each entry's zoneId,
     * formatted yyyy-MM-dd and HH:mm:ss; the minute columns have one decimal (active = elapsed
     * minus paused, never below zero); status is lower-case.
     */
    fun logCsv(entries: List<LogEntry>): ByteArray {
        val sb = StringBuilder()
        appendCsvRecord(sb, LOG_COLUMNS)
        for (entry in entries) {
            appendCsvRecord(
                sb,
                listOf(
                    Format.isoDate(entry.startedAt, entry.zoneId),
                    Format.isoTime(entry.startedAt, entry.zoneId),
                    entry.finishedAt?.let { Format.isoTime(it, entry.zoneId) } ?: "",
                    minutesText(entry.elapsedSec),
                    minutesText(entry.pausedSec),
                    minutesText(activeSec(entry)),
                    entry.workoutName,
                    entry.completedSteps.toString(),
                    entry.totalSteps.toString(),
                    entry.rounds.toString(),
                    statusText(entry),
                    entry.notes,
                    entry.id,
                    entry.workoutId,
                ),
            )
        }
        return csvBytes(sb)
    }

    /**
     * The details CSV, one row per timeline segment (UTF-8 with BOM, CRLF, columns as
     * [DETAIL_COLUMNS]). Sessions come in the order of [entries], each one's segments in start
     * order; entries without details (sessions logged before timelines existed) have no rows.
     * Times are local to the entry's zoneId; since_start is h:mm:ss from the session start;
     * the second columns have one decimal, planned_sec is blank for count-up stretches and
     * paused_sec is blank for pauses and app-closed gaps. A session note on an exercise is
     * written on the last Exercise row of that exercise in that round; a note on an exercise
     * that never ran gets a row of its own (segment "Note") after the session's other rows.
     */
    fun logDetailsCsv(entries: List<LogEntry>, details: Map<String, SessionDetails>): ByteArray {
        val sb = StringBuilder()
        appendCsvRecord(sb, DETAIL_COLUMNS)
        for (row in detailRows(entries, details)) {
            val entry = row.entry
            val segment = row.segment
            appendCsvRecord(
                sb,
                listOf(
                    Format.isoDate(entry.startedAt, entry.zoneId),
                    entry.workoutName,
                    Format.isoTime(entry.startedAt, entry.zoneId),
                    segment?.let { Format.isoTime(it.startedAt, entry.zoneId) } ?: "",
                    segment?.let { sinceStartText(it.startedAt - entry.startedAt) } ?: "",
                    row.ref.round.toString(),
                    if (row.ref.isRest) "" else row.ref.rowNumber.toString(),
                    row.ref.rowName,
                    segment?.kind?.label ?: NOTE_SEGMENT,
                    segment?.plannedMs?.let { secondsText(it) } ?: "",
                    segment?.let { secondsText(it.activeMs) } ?: "",
                    segment?.takeIf { it.hasPausedColumn }?.let { secondsText(it.pausedMs) } ?: "",
                    segment?.endedBy?.label ?: "",
                    row.note,
                    entry.id,
                ),
            )
        }
        return csvBytes(sb)
    }

    /**
     * Both log exports as one formatted .xlsx (see XlsxWriter) with real date/time cells: a
     * "Sessions" sheet with the [logCsv] columns and a "Details" sheet with the [logDetailsCsv]
     * columns.
     */
    fun logXlsx(entries: List<LogEntry>, details: Map<String, SessionDetails>): ByteArray =
        XlsxWriter.write(listOf(logSheet(entries), detailSheet(entries, details)))

    /** The sessions (one row per log entry) as an [XSheet], so other exports can reuse it. */
    fun logSheet(entries: List<LogEntry>): XSheet = XSheet(
        name = SESSIONS_SHEET,
        header = LOG_COLUMNS,
        rows = entries.map { entry ->
            listOf(
                XCell.DateTime(entry.startedAt, entry.zoneId, DateStyle.DATE),
                XCell.DateTime(entry.startedAt, entry.zoneId, DateStyle.TIME),
                entry.finishedAt?.let { XCell.DateTime(it, entry.zoneId, DateStyle.TIME) } ?: XCell.Blank,
                XCell.Number(minutes(entry.elapsedSec)),
                XCell.Number(minutes(entry.pausedSec)),
                XCell.Number(minutes(activeSec(entry))),
                XCell.Text(entry.workoutName),
                XCell.Number(entry.completedSteps.toDouble()),
                XCell.Number(entry.totalSteps.toDouble()),
                XCell.Number(entry.rounds.toDouble()),
                XCell.Text(statusText(entry)),
                XCell.Text(entry.notes, wrap = true),
                XCell.Text(entry.id),
                XCell.Text(entry.workoutId),
            )
        },
        columnWidths = LOG_COLUMN_WIDTHS,
    )

    /** The timeline rows of [logDetailsCsv] as an [XSheet]; numbers are rounded to one decimal like the CSV. */
    fun detailSheet(entries: List<LogEntry>, details: Map<String, SessionDetails>): XSheet = XSheet(
        name = DETAILS_SHEET,
        header = DETAIL_COLUMNS,
        rows = detailRows(entries, details).map { row ->
            val entry = row.entry
            val segment = row.segment
            listOf(
                XCell.DateTime(entry.startedAt, entry.zoneId, DateStyle.DATE),
                XCell.Text(entry.workoutName),
                XCell.DateTime(entry.startedAt, entry.zoneId, DateStyle.TIME),
                segment?.let { XCell.DateTime(it.startedAt, entry.zoneId, DateStyle.TIME) } ?: XCell.Blank,
                segment?.let { XCell.Text(sinceStartText(it.startedAt - entry.startedAt)) } ?: XCell.Blank,
                XCell.Number(row.ref.round.toDouble()),
                if (row.ref.isRest) XCell.Blank else XCell.Number(row.ref.rowNumber.toDouble()),
                XCell.Text(row.ref.rowName),
                XCell.Text(segment?.kind?.label ?: NOTE_SEGMENT),
                segment?.plannedMs?.let { XCell.Number(seconds(it)) } ?: XCell.Blank,
                segment?.let { XCell.Number(seconds(it.activeMs)) } ?: XCell.Blank,
                segment?.takeIf { it.hasPausedColumn }?.let { XCell.Number(seconds(it.pausedMs)) } ?: XCell.Blank,
                segment?.endedBy?.let { XCell.Text(it.label) } ?: XCell.Blank,
                XCell.Text(row.note, wrap = true),
                XCell.Text(entry.id),
            )
        },
        columnWidths = DETAIL_COLUMN_WIDTHS,
    )

    // ---- details rows ----

    /** One row of the details exports before it becomes CSV text or sheet cells. [segment] is null for a note-only row. */
    private class DetailRow(val entry: LogEntry, val ref: StepRef, val segment: Segment?, val note: String)

    private fun detailRows(entries: List<LogEntry>, details: Map<String, SessionDetails>): List<DetailRow> {
        val rows = ArrayList<DetailRow>()
        for (entry in entries) {
            val d = details[entry.id] ?: continue
            val segments = d.segments.sortedBy { it.startedAt }
            // A note belongs after the exercise it describes: on its last run if it was repeated (Back, Start from here).
            val lastExercise = HashMap<StepKey, Int>()
            segments.forEachIndexed { index, s -> if (s.kind == SegmentKind.EXERCISE) lastExercise[s.ref.key] = index }
            segments.forEachIndexed { index, s ->
                val note = if (lastExercise[s.ref.key] == index) d.note(s.ref.key)?.text.orEmpty() else ""
                rows += DetailRow(entry, s.ref, s, note)
            }
            d.notes
                .filter { it.ref.key !in lastExercise && it.text.isNotBlank() }
                .distinctBy { it.ref.key }
                .sortedWith(compareBy<StepNote> { it.ref.round }.thenBy { it.ref.rowNumber })
                .forEach { rows += DetailRow(entry, it.ref, null, it.text) }
        }
        return rows
    }

    /** Pauses and app-closed gaps are themselves paused time, so their paused column stays blank. */
    private val Segment.hasPausedColumn: Boolean
        get() = kind != SegmentKind.PAUSE && kind != SegmentKind.APP_CLOSED

    // ---- CSV helpers ----

    /**
     * One field per RFC 4180: quoted when it contains a comma, a double quote, CR or LF, with
     * embedded double quotes doubled. Anything else is written as-is.
     */
    fun csvField(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\r' || it == '\n' }
        if (!needsQuotes) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    private fun appendCsvRecord(sb: StringBuilder, fields: List<String>) {
        fields.forEachIndexed { index, field ->
            if (index > 0) sb.append(',')
            sb.append(csvField(field))
        }
        sb.append(CRLF)
    }

    private fun csvBytes(sb: StringBuilder): ByteArray {
        val body = sb.toString().toByteArray(StandardCharsets.UTF_8)
        return UTF8_BOM + body
    }

    private fun secondsOrBlank(seconds: Int?): String = seconds?.takeIf { it > 0 }?.toString() ?: ""

    /** Wall-clock time minus pauses, never below zero. */
    private fun activeSec(entry: LogEntry): Int = (entry.elapsedSec - entry.pausedSec).coerceAtLeast(0)

    /** Minutes with one decimal, rounded half up, for the CSV. */
    private fun minutesText(seconds: Int): String = String.format(Locale.US, "%.1f", seconds / 60.0)

    /** Minutes rounded to one decimal, so the spreadsheet shows the same figures as the CSV. */
    private fun minutes(seconds: Int): Double = Math.round(seconds / 6.0) / 10.0

    /** Milliseconds as whole tenths of a second, rounded half up. */
    private fun tenths(ms: Long): Long = Math.floorDiv(ms + 50, 100L)

    /** Seconds with one decimal ("12.5"), for the CSV. */
    private fun secondsText(ms: Long): String = String.format(Locale.US, "%.1f", tenths(ms) / 10.0)

    /** Seconds rounded to one decimal, so the spreadsheet shows the same figures as the CSV. */
    private fun seconds(ms: Long): Double = tenths(ms) / 10.0

    /** "0:05:13", "1:02:03": hours, minutes and whole seconds since the session started; negative clamps to 0:00:00. */
    private fun sinceStartText(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000
        return String.format(Locale.US, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    }

    private fun statusText(entry: LogEntry): String = entry.status.name.lowercase(Locale.US)
}
