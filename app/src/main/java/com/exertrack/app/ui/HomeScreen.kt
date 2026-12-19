package com.exertrack.app.ui

import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.exertrack.app.AppGraph
import com.exertrack.app.data.MediaFiles
import com.exertrack.app.data.Workout
import com.exertrack.app.io.Exporters
import com.exertrack.app.ui.theme.ExColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How many of the workouts about to be deleted the question names. */
private const val NAMES_IN_QUESTION = 5

/** Keeps the selected workouts across a configuration change or process restart. */
private val IdSetSaver = listSaver<Set<String>, String>(save = { it.toList() }, restore = { it.toSet() })

/**
 * Workout list (see docs/DESIGN.md). "New workout" creates one through the repository and calls
 * [onEditWorkout] with its id. Card menu: Edit, Duplicate, Rename, Export CSV, Select, Delete
 * (confirm). "Select" turns the cards into checkboxes for deleting several workouts at once.
 */
@Composable
fun HomeScreen(
    onOpenWorkout: (workoutId: String) -> Unit,
    onEditWorkout: (workoutId: String) -> Unit,
    onImport: () -> Unit,
    onLog: () -> Unit,
    onSettings: () -> Unit,
) {
    val repository = AppGraph.repository
    val workouts by repository.workouts.collectAsState()
    val session by AppGraph.engine.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val snackbar = remember { SnackbarHostState() }

    // The repository's list order is the user's order: press and hold a card to drag it.
    val sorted = workouts
    val listState = rememberLazyListState()
    val reorder = rememberReorderState(listState) { from, to -> repository.moveWorkout(from as String, to as String) }

    // Ids rather than Workout objects: the activity can be recreated (rotation, background kill)
    // while the rename dialog or the Save-as picker is up, and only saveable state survives that.
    var renameTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<Workout?>(null) }
    var exportTargetId by rememberSaveable { mutableStateOf<String?>(null) }

    fun notify(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    // ---- selecting several workouts ----
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable(stateSaver = IdSetSaver) { mutableStateOf(emptySet<String>()) }
    // The card tapped last; pressing and holding another one selects everything from here to there.
    var anchorId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeleteSelected by rememberSaveable { mutableStateOf(false) }

    // The workout of a running session can be neither selected nor deleted.
    val runningId = session.workout?.id?.takeIf { session.isActive }
    val selectable = workouts.filter { it.id != runningId }
    val selected = selectable.filter { it.id in selectedIds }

    fun setSelecting(on: Boolean, first: String? = null) {
        selecting = on
        selectedIds = setOfNotNull(first)
        anchorId = first
    }

    fun notifyRunning(workout: Workout) = notify("${workout.name} is running. End the workout before deleting it.")

    fun toggleSelected(workout: Workout) {
        if (workout.id == runningId) {
            notifyRunning(workout)
            return
        }
        selectedIds = if (workout.id in selectedIds) selectedIds - workout.id else selectedIds + workout.id
        anchorId = workout.id
    }

    fun selectUpTo(workout: Workout) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val to = workouts.indexOfFirst { it.id == workout.id }
        val from = workouts.indexOfFirst { it.id == anchorId }.takeIf { it >= 0 } ?: to
        if (to < 0) return
        selectedIds = selectedIds + workouts.subList(minOf(from, to), maxOf(from, to) + 1).map { it.id }
        anchorId = workout.id
    }

    BackHandler(enabled = selecting) { setSelecting(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(Exporters.MIME_CSV)
    ) { uri ->
        val target = exportTargetId?.let(repository::workout)
        exportTargetId = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (target == null) {
                // The picker has already created the document; do not leave an empty file behind.
                withContext(Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
                snackbar.showSnackbar("Export failed: the workout could not be found")
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { Files.writeTo(context, uri, Exporters.workoutCsv(target)) }
            }
            snackbar.showSnackbar(
                result.fold(
                    onSuccess = { "Exported ${target.name} as CSV" },
                    onFailure = { "Export failed: ${it.message ?: "could not write the file"}" },
                )
            )
        }
    }

    Scaffold(
        containerColor = ExColors.background,
        contentColor = ExColors.text,
        topBar = {
            val textPadding = PaddingValues(horizontal = 8.dp)
            if (selecting) {
                val all = selected.size == selectable.size
                ExTopBar(
                    title = if (selected.isEmpty()) "Select workouts" else "${selected.size} selected",
                    onBack = { setSelecting(false) },
                    backIcon = Icons.Filled.Close,
                    backLabel = "Stop selecting",
                    actions = {
                        TextButton(
                            onClick = { selectedIds = if (all) emptySet() else selectable.map { it.id }.toSet() },
                            enabled = selectable.isNotEmpty(),
                            contentPadding = textPadding,
                        ) {
                            Text(if (all && selected.isNotEmpty()) "Select none" else "Select all")
                        }
                        IconButton(onClick = { confirmDeleteSelected = true }, enabled = selected.isNotEmpty()) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = "Delete the selected workouts",
                                tint = if (selected.isNotEmpty()) ExColors.danger else ExColors.textDim,
                            )
                        }
                    },
                )
            } else {
                ExTopBar(
                    title = "Exertrack",
                    actions = {
                        if (workouts.isNotEmpty()) {
                            TextButton(onClick = { setSelecting(true) }, contentPadding = textPadding) { Text("Select") }
                        }
                        TextButton(onClick = onImport, contentPadding = textPadding) { Text("Import") }
                        IconButton(onClick = onLog) {
                            Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Workout log")
                        }
                        IconButton(onClick = onSettings) {
                            Icon(Icons.Filled.Settings, contentDescription = "Settings")
                        }
                    },
                )
            }
        },
        floatingActionButton = {
            if (!selecting) ExtendedFloatingActionButton(
                onClick = {
                    val created = repository.newWorkout()
                    onEditWorkout(created.id)
                },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("New workout") },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (sorted.isEmpty()) {
            EmptyState(
                text = "No workouts yet.\nTap New workout to build one, or Import a spreadsheet.",
                modifier = Modifier.padding(padding),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (selecting || sorted.size > 1) {
                    item(key = "hint") {
                        Text(
                            text = if (selecting) {
                                "Tap workouts to select them. To select a whole stretch, tap the first one, then press and hold the last."
                            } else {
                                "Press and hold a workout to move it"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = ExColors.textDim,
                            modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                        )
                    }
                }
                items(sorted, key = { it.id }) { workout ->
                    if (selecting) {
                        SelectableWorkoutCard(
                            workout = workout,
                            selected = workout.id in selectedIds && workout.id != runningId,
                            enabled = workout.id != runningId,
                            modifier = Modifier.animateItem(),
                            onToggle = { toggleSelected(workout) },
                            onSelectUpTo = { selectUpTo(workout) },
                        )
                        return@items
                    }
                    WorkoutCard(
                        workout = workout,
                        modifier = Modifier
                            .reorderable(reorder, workout.id)
                            .then(if (reorder.isDragging(workout.id)) Modifier else Modifier.animateItem()),
                        onOpen = { onOpenWorkout(workout.id) },
                        onEdit = { onEditWorkout(workout.id) },
                        onDuplicate = {
                            scope.launch {
                                // Copying a video can take a moment: do the file work off the main
                                // thread first, then build the duplicate from the copies.
                                val source = repository.workout(workout.id)
                                val copies = withContext(Dispatchers.IO) {
                                    source?.rows?.mapNotNull { it.media }?.distinct()
                                        ?.associateWith { MediaFiles.copy(context, it) }
                                        .orEmpty()
                                }
                                val copy = repository.duplicateWorkout(workout.id) { media -> copies[media] }
                                // Copies nothing references (the workout changed or vanished meanwhile) are swept.
                                if (copy != null) notify("Created ${copy.name}") else repository.sweepMedia()
                            }
                        },
                        onRename = { renameTargetId = workout.id },
                        onExport = {
                            exportTargetId = workout.id
                            exportLauncher.launch(Format.fileStem(workout.name) + ".csv")
                        },
                        onSelect = {
                            setSelecting(true)
                            toggleSelected(workout)
                        },
                        onDelete = { if (workout.id == runningId) notifyRunning(workout) else deleteTarget = workout },
                    )
                }
            }
        }
    }

    renameTargetId?.let { id -> workouts.firstOrNull { it.id == id } }?.let { workout ->
        RenameDialog(
            workout = workout,
            onConfirm = { newName ->
                renameTargetId = null
                repository.renameWorkout(workout.id, newName)
            },
            onDismiss = { renameTargetId = null },
        )
    }

    deleteTarget?.let { workout ->
        ConfirmDialog(
            title = "Delete ${workout.name}?",
            text = "The workout is removed from this list. Its entries in the log are kept.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                deleteTarget = null
                repository.deleteWorkout(workout.id)
                notify("Deleted ${workout.name}")
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (confirmDeleteSelected && selected.isNotEmpty()) {
        val one = selected.singleOrNull()
        ConfirmDialog(
            title = if (one != null) "Delete ${one.name}?" else "Delete ${selected.size} workouts?",
            text = if (one != null) "The workout is removed from this list. Its entries in the log are kept."
                else namesOf(selected) + "\n\nThey are removed from this list. Their entries in the log are kept.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                confirmDeleteSelected = false
                repository.deleteWorkouts(selected.map { it.id }.toSet())
                notify("Deleted ${one?.name ?: "${selected.size} workouts"}")
                setSelecting(false)
            },
            onDismiss = { confirmDeleteSelected = false },
        )
    }
}

/** The first few names, one per line, and how many more there are. */
private fun namesOf(workouts: List<Workout>): String {
    // "and 1 more" takes the line the last name could have had.
    val shown = if (workouts.size <= NAMES_IN_QUESTION + 1) workouts else workouts.take(NAMES_IN_QUESTION)
    val rest = workouts.size - shown.size
    return shown.joinToString("\n") { it.name } + if (rest > 0) "\nand $rest more" else ""
}

/** A card while selecting: tap to select it or not, press and hold to select everything up to it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SelectableWorkoutCard(
    workout: Workout,
    selected: Boolean,
    /** False for the workout that is running, which cannot be selected. */
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
    onSelectUpTo: () -> Unit,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(CardDefaults.shape)
            .combinedClickable(role = Role.Checkbox, onLongClick = onSelectUpTo, onClick = onToggle)
            .semantics { toggleableState = ToggleableState(selected) },
        colors = CardDefaults.cardColors(
            containerColor = if (selected) ExColors.surfaceHigh else ExColors.surface,
            contentColor = ExColors.text,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The whole card is the touch target.
            Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(16.dp))
            WorkoutLines(workout, Modifier.weight(1f))
        }
    }
}

@Composable
private fun WorkoutCard(
    workout: Workout,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Card(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = ExColors.surface, contentColor = ExColors.text),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, top = 16.dp, bottom = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WorkoutLines(workout, Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        Icons.Filled.MoreVert,
                        contentDescription = "More options for ${workout.name}",
                        tint = ExColors.text,
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = ExColors.surfaceHigh,
                ) {
                    MenuEntry("Edit") { menuOpen = false; onEdit() }
                    MenuEntry("Duplicate") { menuOpen = false; onDuplicate() }
                    MenuEntry("Rename") { menuOpen = false; onRename() }
                    MenuEntry("Export CSV") { menuOpen = false; onExport() }
                    MenuEntry("Select") { menuOpen = false; onSelect() }
                    DropdownMenuItem(
                        text = { Text("Delete", color = ExColors.danger) },
                        onClick = { menuOpen = false; onDelete() },
                    )
                }
            }
        }
    }
}

/** What a card says about its workout: name, size and length, when it was last used. */
@Composable
private fun WorkoutLines(workout: Workout, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            text = workout.name,
            style = MaterialTheme.typography.titleLarge,
            color = ExColors.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = Format.workoutSummary(workout),
            style = MaterialTheme.typography.bodyMedium,
            color = ExColors.textDim,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = lastUsedLine(workout),
            style = MaterialTheme.typography.bodyMedium,
            color = ExColors.textDim,
        )
    }
}

@Composable
private fun MenuEntry(label: String, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label, color = ExColors.text) }, onClick = onClick)
}

private fun lastUsedLine(workout: Workout): String =
    workout.lastUsedAt?.let { "Last used " + Format.date(it) } ?: "Never used"

@Composable
private fun RenameDialog(
    workout: Workout,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by rememberSaveable(workout.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(workout.name, selection = TextRange(0, workout.name.length)))
    }
    val focusRequester = remember { FocusRequester() }
    val canSave = value.text.isNotBlank()

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename workout") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canSave) onConfirm(value.text.trim()) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.text.trim()) }, enabled = canSave) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
