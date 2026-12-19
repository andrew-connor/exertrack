package com.exertrack.app.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.exertrack.app.AppGraph
import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.Segment
import com.exertrack.app.data.SegmentKind
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.io.Exporters
import com.exertrack.app.ui.theme.ExColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Workout log list, filter, full-screen detail (session notes, exercise notes, timeline, delete),
 * and the exports: sessions CSV, details CSV and XLSX, saved or shared (see docs/DESIGN.md).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(onBack: () -> Unit): Unit {
    val repository = AppGraph.repository
    val entries by repository.log.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    /** Workout name to show, or null for all. */
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<LogEntry?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var filterOpen by remember { mutableStateOf(false) }

    val names = remember(entries) {
        entries.map { it.workoutName }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
    LaunchedEffect(names) {
        // The filtered workout's last entry was deleted: fall back to everything.
        val current = filter
        if (current != null && names.none { it == current }) filter = null
    }
    val filtered = remember(entries, filter) {
        val name = filter
        if (name == null) entries else entries.filter { it.workoutName == name }
    }
    val listItems = remember(filtered) { groupByDay(filtered) }
    val selected = selectedId?.let { id -> entries.firstOrNull { it.id == id } }

    fun notify(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    suspend fun buildBytes(entriesToExport: List<LogEntry>, kind: LogExport): ByteArray {
        if (kind == LogExport.SESSIONS_CSV) {
            return withContext(Dispatchers.Default) { Exporters.logCsv(entriesToExport) }
        }
        // Each session's details come from its own file; read them for this export only,
        // without keeping them all in memory.
        val details: Map<String, SessionDetails> = withContext(Dispatchers.IO) {
            entriesToExport.mapNotNull { e -> repository.readDetails(e.id)?.let { e.id to it } }.toMap()
        }
        return withContext(Dispatchers.Default) {
            if (kind == LogExport.DETAILS_CSV) Exporters.logDetailsCsv(entriesToExport, details)
            else Exporters.logXlsx(entriesToExport, details)
        }
    }

    fun exportTo(uri: Uri, kind: LogExport) {
        val toExport = filtered
        val app = context.applicationContext
        // The picker has already created the (empty) file, so the export must finish even if
        // this screen is left meanwhile: it runs in the app's scope, not the screen's.
        AppGraph.mainScope.launch {
            val result = runCatching {
                val bytes = buildBytes(toExport, kind)
                withContext(Dispatchers.IO) { Files.writeTo(app, uri, bytes) }
            }
            val message = result.fold(
                onSuccess = { "Saved" },
                onFailure = { "Export failed: ${it.message ?: "could not write the file"}" },
            )
            if (scope.isActive) scope.launch { snackbar.showSnackbar(message) }
            else Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun share(kind: LogExport) {
        val toExport = filtered
        scope.launch {
            val result = runCatching {
                val bytes = buildBytes(toExport, kind)
                Files.share(context, bytes, kind.fileName(System.currentTimeMillis()), kind.mime)
            }
            result.onFailure { snackbar.showSnackbar("Share failed: ${it.message ?: "could not build the file"}") }
        }
    }

    val exportSessionsCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(Exporters.MIME_CSV)) { uri ->
        if (uri != null) exportTo(uri, LogExport.SESSIONS_CSV)
    }
    val exportDetailsCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(Exporters.MIME_CSV)) { uri ->
        if (uri != null) exportTo(uri, LogExport.DETAILS_CSV)
    }
    val exportXlsx = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(Exporters.MIME_XLSX)) { uri ->
        if (uri != null) exportTo(uri, LogExport.XLSX)
    }

    Scaffold(
        containerColor = ExColors.background,
        contentColor = ExColors.text,
        topBar = {
            ExTopBar(
                title = "Log",
                onBack = onBack,
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "Export options")
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            containerColor = ExColors.surfaceHigh,
                        ) {
                            val hasEntries = filtered.isNotEmpty()
                            MenuEntry("Export session summaries (CSV)", hasEntries) {
                                menuOpen = false
                                exportSessionsCsv.launch(LogExport.SESSIONS_CSV.fileName(System.currentTimeMillis()))
                            }
                            MenuEntry("Export step-by-step details (CSV)", hasEntries) {
                                menuOpen = false
                                exportDetailsCsv.launch(LogExport.DETAILS_CSV.fileName(System.currentTimeMillis()))
                            }
                            MenuEntry("Export both in one Excel file", hasEntries) {
                                menuOpen = false
                                exportXlsx.launch(LogExport.XLSX.fileName(System.currentTimeMillis()))
                            }
                            MenuEntry("Share session summaries (CSV)", hasEntries) {
                                menuOpen = false
                                share(LogExport.SESSIONS_CSV)
                            }
                            MenuEntry("Share step-by-step details (CSV)", hasEntries) {
                                menuOpen = false
                                share(LogExport.DETAILS_CSV)
                            }
                            MenuEntry("Share both in one Excel file", hasEntries) {
                                menuOpen = false
                                share(LogExport.XLSX)
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (entries.isEmpty()) {
            EmptyState(
                text = "No sessions logged yet.\nEvery workout you start shows up here.",
                modifier = Modifier.padding(padding),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                ExposedDropdownMenuBox(
                    expanded = filterOpen,
                    onExpandedChange = { filterOpen = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    OutlinedTextField(
                        value = filter ?: "All workouts",
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text("Show") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = filterOpen) },
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                    )
                    ExposedDropdownMenu(
                        expanded = filterOpen,
                        onDismissRequest = { filterOpen = false },
                        containerColor = ExColors.surfaceHigh,
                    ) {
                        DropdownMenuItem(
                            text = { Text("All workouts", color = ExColors.text) },
                            onClick = {
                                filter = null
                                filterOpen = false
                            },
                        )
                        names.forEach { name ->
                            DropdownMenuItem(
                                text = { Text(name, color = ExColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = {
                                    filter = name
                                    filterOpen = false
                                },
                            )
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    EmptyState("No sessions for this workout yet.")
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(count = listItems.size, key = { listItems[it].key }) { index ->
                            when (val item = listItems[index]) {
                                is LogListItem.DayHeader -> Text(
                                    text = item.day,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = ExColors.textDim,
                                    modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp),
                                )
                                is LogListItem.Row -> LogRow(entry = item.entry, onClick = { selectedId = item.entry.id })
                            }
                        }
                    }
                }
            }
        }
    }

    selected?.let { entry ->
        LogDetailView(
            entry = entry,
            onSaveNotes = { notes -> repository.updateLogNotes(entry.id, notes) },
            onDelete = { deleteTarget = entry },
            onClose = { selectedId = null },
        )
    }

    deleteTarget?.let { entry ->
        ConfirmDialog(
            title = "Delete this entry?",
            text = "${entry.workoutName} on ${Format.date(entry.startedAt, entry.zoneId)} is removed from the log. This cannot be undone.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                deleteTarget = null
                if (selectedId == entry.id) selectedId = null
                repository.deleteLogEntry(entry.id)
                notify("Entry deleted")
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

// ---- list ----

private sealed class LogListItem(val key: String) {
    class DayHeader(val day: String) : LogListItem("day:$day")
    class Row(val entry: LogEntry) : LogListItem(entry.id)
}

/** Entries (already newest first) with a header before the first entry of each day. */
private fun groupByDay(entries: List<LogEntry>): List<LogListItem> {
    val items = ArrayList<LogListItem>(entries.size + 8)
    var lastDay: String? = null
    for (entry in entries) {
        val day = Format.date(entry.startedAt, entry.zoneId)
        if (day != lastDay) {
            items += LogListItem.DayHeader(day)
            lastDay = day
        }
        items += LogListItem.Row(entry)
    }
    return items
}

@Composable
private fun LogRow(entry: LogEntry, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = ExColors.surface, contentColor = ExColors.text),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = entry.workoutName,
                style = MaterialTheme.typography.titleMedium,
                color = ExColors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summaryLine(entry),
                style = MaterialTheme.typography.bodyMedium,
                color = ExColors.textDim,
            )
            val preview = notePreview(entry.notes)
            if (preview.isNotEmpty()) {
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/** "7:05 AM - 7:31 AM · 14/14 · completed" */
private fun summaryLine(entry: LogEntry): String {
    val end = entry.finishedAt?.let { Format.time(it, entry.zoneId) } ?: "in progress"
    return "${Format.time(entry.startedAt, entry.zoneId)} - $end · ${entry.completedSteps}/${entry.totalSteps} · ${statusText(entry)}"
}

private fun statusText(entry: LogEntry): String = entry.status.name.lowercase().replace('_', ' ')

// ---- exports ----

/** The log exports and their default file names ("exertrack-log-sessions-2026-09-14.csv"). */
private enum class LogExport(val prefix: String, val ext: String, val mime: String) {
    SESSIONS_CSV("exertrack-log-sessions", "csv", Exporters.MIME_CSV),
    DETAILS_CSV("exertrack-log-details", "csv", Exporters.MIME_CSV),
    XLSX("exertrack-log", "xlsx", Exporters.MIME_XLSX);

    fun fileName(now: Long): String = Format.exportFileName(prefix, ext, now)
}

// ---- detail ----

/**
 * One session over the whole screen: date and times, elapsed / paused / active, exercises, rounds
 * and status, the session notes with Save, the exercise notes (tap one to edit it; it is saved
 * at once) and the step-by-step timeline. Sessions logged before timelines existed show a line
 * saying so instead. A running session shows its timeline so far and cannot be deleted here.
 */
@Composable
private fun LogDetailView(
    entry: LogEntry,
    onSaveNotes: (notes: String) -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
) {
    // Saveable so a draft typed before rotation survives together with the view itself.
    var notes by rememberSaveable(entry.id) { mutableStateOf(entry.notes) }
    var savedHere by remember(entry.id) { mutableStateOf(false) }
    var noteEdit by rememberSaveable(entry.id, stateSaver = NoteEditSaver) { mutableStateOf<NoteEdit?>(null) }
    val load = rememberSessionDetails(entry.id)
    val details = load.details
    val steps = remember(details) { details?.exerciseSteps().orEmpty() }
    val segments = details?.segments.orEmpty()
    // The engine still owns a running session's entry and rewrites it on every transition,
    // so deleting it here would only be undone; discard it from the workout screen instead.
    val running = entry.status == SessionStatus.IN_PROGRESS
    val changed = notes != entry.notes

    FullScreenDialog(onDismissRequest = onClose) {
        Column(Modifier.fillMaxSize()) {
            ExTopBar(
                title = entry.workoutName,
                onBack = onClose,
                actions = {
                    if (!running) {
                        TextButton(onClick = onDelete) { Text("Delete", color = ExColors.danger) }
                    }
                },
            )
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "summary") {
                    Column(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = Format.date(entry.startedAt, entry.zoneId),
                            style = MaterialTheme.typography.titleMedium,
                            color = ExColors.text,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        val end = entry.finishedAt?.let { Format.time(it, entry.zoneId) } ?: "in progress"
                        DetailRow("Time", "${Format.time(entry.startedAt, entry.zoneId)} - $end")
                        DetailRow("Elapsed", Format.clock(entry.elapsedSec))
                        DetailRow("Paused", Format.clock(entry.pausedSec))
                        DetailRow("Active", Format.active(entry))
                        DetailRow("Exercises", "${entry.completedSteps}/${entry.totalSteps}")
                        DetailRow("Rounds", entry.rounds.toString())
                        DetailRow("Status", statusText(entry))
                        if (running) {
                            Text(
                                text = "This session is still running.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ExColors.textDim,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
                item(key = "notes") {
                    Column(Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = notes,
                            onValueChange = {
                                notes = it
                                savedHere = false
                            },
                            label = { Text("Notes") },
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (savedHere && !changed) {
                                Text("Notes saved", style = MaterialTheme.typography.bodyMedium, color = ExColors.textDim)
                                Spacer(Modifier.width(8.dp))
                            }
                            TextButton(
                                onClick = {
                                    onSaveNotes(notes)
                                    savedHere = true
                                },
                                enabled = changed,
                            ) {
                                Text("Save")
                            }
                        }
                    }
                }
                when {
                    details != null -> {
                        exerciseNoteItems(steps, details, entry.rounds) { ref ->
                            noteEdit = NoteEdit(entry.id, ref, entry.rounds)
                        }
                        item(key = "timeline-header") { DetailSectionHeader("Timeline") }
                        if (segments.isEmpty()) {
                            item(key = "timeline-empty") { DimLine("Nothing recorded yet.") }
                        } else {
                            items(count = segments.size, key = { "segment:$it" }) { index ->
                                TimelineRow(segment = segments[index], sessionStart = entry.startedAt, rounds = entry.rounds)
                            }
                        }
                    }
                    load.loaded -> item(key = "no-details") {
                        DimLine(
                            text = "No step-by-step record for this workout. " +
                                "Timelines are kept for workouts started after this update.",
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
            }
        }

        noteEdit?.let { edit ->
            NoteEditDialog(
                target = edit.ref,
                rounds = edit.rounds,
                initialText = details?.note(edit.ref.key)?.text.orEmpty(),
                onSave = { text ->
                    noteEdit = null
                    AppGraph.repository.updateStepNote(edit.sessionId, edit.ref, text)
                },
                onDismiss = { noteEdit = null },
            )
        }
    }
}

/**
 * One stretch of the timeline: time since the session started, what it was and for which
 * exercise, then how long it ran ("of" the planned length for countdowns), how it ended
 * ("running" while still open) and any time paused. Pauses and app-closed gaps are quieter.
 */
@Composable
private fun TimelineRow(segment: Segment, sessionStart: Long, rounds: Int) {
    val minor = segment.kind == SegmentKind.PAUSE || segment.kind == SegmentKind.APP_CLOSED
    val title = buildAnnotatedString {
        withStyle(SpanStyle(color = segmentColor(segment.kind))) { append(segment.kind.label) }
        if (segment.kind != SegmentKind.REST || !segment.ref.isRest) {
            append(" · ")
            append(Format.stepLabel(segment.ref, rounds))
        } else if (rounds > 1) {
            // A rest has no name to add to the word "Rest" already there.
            append(" · Round ${segment.ref.round}")
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (minor) 0.6f else 1f)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            text = Format.elapsed(segment.startedAt - sessionStart),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = ExColors.textDim,
            maxLines = 1,
            modifier = Modifier.width(textWidth(56.dp)),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = if (minor) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                color = if (minor) ExColors.textDim else ExColors.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = segmentDetail(segment),
                style = MaterialTheme.typography.bodyMedium,
                color = ExColors.textDim,
            )
        }
    }
}

/** "45 s of 45 s · Time up · paused 0:12"; a stretch still open says "running" instead of how it ended. */
private fun segmentDetail(segment: Segment): String {
    val parts = ArrayList<String>(3)
    val actual = Format.span(segment.activeMs)
    parts += segment.plannedMs?.let { "$actual of ${Format.span(it)}" } ?: actual
    val ended = if (segment.endedAt == null) "running" else segment.endedBy?.label
    if (ended != null) parts += ended
    if (segment.pausedMs > 0) parts += "paused ${Format.clockMs(segment.pausedMs)}"
    return parts.joinToString(" · ")
}

/** The workout screen's phase colours, so the timeline reads the way the session looked. */
private fun segmentColor(kind: SegmentKind): Color = when (kind) {
    SegmentKind.EXERCISE -> ExColors.go
    SegmentKind.REST -> ExColors.rest
    SegmentKind.LEAD_IN, SegmentKind.ANNOUNCE, SegmentKind.WAIT -> ExColors.waiting
    SegmentKind.PAUSE -> ExColors.paused
    SegmentKind.APP_CLOSED -> ExColors.textDim
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = ExColors.textDim,
            modifier = Modifier.width(textWidth(76.dp)),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = ExColors.text,
        )
    }
}

/**
 * One option of the export menu, as wide as its name. (A DropdownMenuItem stops at 280 dp, which
 * breaks these names in two when the phone's text is set large.)
 */
@Composable
private fun MenuEntry(label: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) ExColors.text else ExColors.textDim,
        )
    }
}
