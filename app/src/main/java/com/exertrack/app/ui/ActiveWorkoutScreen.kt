package com.exertrack.app.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exertrack.app.AppGraph
import com.exertrack.app.data.MediaKind
import com.exertrack.app.data.RowMedia
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.StepKey
import com.exertrack.app.data.WorkoutRow
import com.exertrack.app.engine.Phase
import com.exertrack.app.engine.SessionState
import com.exertrack.app.ui.theme.ExColors
import kotlinx.coroutines.launch

/** The list stops following the current step for this long after the user scrolls it. */
private const val FOLLOW_PAUSE_MS = 10_000L

/** Keeps the open media viewer across a configuration change or process restart. */
private val MediaSaver = listSaver<RowMedia?, String>(
    save = { media -> if (media == null) emptyList() else listOf(media.file, media.kind.name) },
    restore = { saved -> if (saved.size < 2) null else runCatching { RowMedia(saved[0], MediaKind.valueOf(saved[1])) }.getOrNull() },
)

/**
 * The workout screen (see docs/DESIGN.md): counter, phase label, big clock, exercise name and
 * notes, a Note button for the session note on the current (or just finished) exercise, step
 * list that follows the current step, Back / primary / Skip buttons, edit sheet, End-workout
 * sheet, completion screen. Loads the workout into the engine when shown in IDLE.
 * [onEditWorkout] opens the table editor (only offered while no session is active).
 */
@Composable
fun ActiveWorkoutScreen(
    workoutId: String,
    onBack: () -> Unit,
    onEditWorkout: (workoutId: String) -> Unit,
): Unit {
    val engine = AppGraph.engine
    val repository = AppGraph.repository
    val state by engine.state.collectAsState()
    val workouts by repository.workouts.collectAsState()
    val settings by repository.settings.collectAsState()
    val allDetails by repository.details.collectAsState()
    val workout = remember(workouts, workoutId) { workouts.firstOrNull { it.id == workoutId } }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // Keep the engine in step with the repository copy of this workout: load it when the screen
    // opens (or after another workout's session ends), push edits made elsewhere into a running
    // session. The engine ignores load() while a session for a different workout is active.
    LaunchedEffect(workoutId, workout, state.workout?.id, state.isActive) {
        val target = workout
        if (target == null) {
            onBack()
            return@LaunchedEffect
        }
        val current = engine.state.value
        val loaded = current.workout
        when {
            loaded?.id != target.id -> engine.load(target)
            loaded != target -> if (current.isActive) engine.updateWorkout(target) else engine.load(target)
        }
    }

    // The workout the engine is showing, in its freshest repository form (edits are based on it).
    val loadedWorkout = state.workout?.let { shown -> workouts.firstOrNull { it.id == shown.id } ?: shown }
    val otherWorkoutRunning = state.isActive && state.workout != null && state.workout?.id != workoutId
    val workoutNotes = (loadedWorkout ?: workout)?.notes.orEmpty()
    val hasWorkoutNotes = workoutNotes.isNotBlank()

    // Saveable so a configuration change or process restart brings the open sheet or dialog
    // back (RowEditSheet restores its own typed fields once it is composed again).
    var showEndSheet by rememberSaveable { mutableStateOf(false) }
    var editStep by rememberSaveable { mutableStateOf<Int?>(null) }
    var jumpStep by rememberSaveable { mutableStateOf<Int?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var notesExpanded by remember(state.stepIndex) { mutableStateOf(false) }
    var workoutNotesExpanded by remember(state.workout?.id) { mutableStateOf(false) }
    var showWorkoutNotes by rememberSaveable { mutableStateOf(false) }
    // The photo or video open in the full-screen viewer. The session keeps running underneath:
    // a glance at a form video during a rest must not stop the clock.
    var viewing by rememberSaveable(stateSaver = MediaSaver) { mutableStateOf<RowMedia?>(null) }
    // The exercise note being written. Like the media viewer it never pauses the clock, and the
    // session and exercise are fixed when it opens, whatever the workout does meanwhile.
    var noteEdit by rememberSaveable(stateSaver = NoteEditSaver) { mutableStateOf<NoteEdit?>(null) }

    // This session's timeline and exercise notes, for the note previews in the step list.
    val sessionDetails = state.sessionId?.let { allDetails[it] }
    val noteLabel = noteButtonLabel(state)

    val rows = state.rows
    val rounds = state.rounds
    val stepItems = remember(rows.size, rounds, state.totalSteps) { buildStepItems(rows.size, rounds, state.totalSteps) }
    val currentItemIndex = stepItemIndex(state.stepIndex, rows.size, rounds)
    val currentItemIndexState = rememberUpdatedState(currentItemIndex)

    // ---- step list auto-follow ----
    val listState = rememberLazyListState()
    var lastUserScrollAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start || interaction is DragInteraction.Stop || interaction is DragInteraction.Cancel) {
                lastUserScrollAt = SystemClock.elapsedRealtime()
            }
        }
    }
    LaunchedEffect(currentItemIndex, stepItems.size) {
        if (stepItems.isEmpty()) return@LaunchedEffect
        if (SystemClock.elapsedRealtime() - lastUserScrollAt >= FOLLOW_PAUSE_MS) {
            listState.scrollToCurrent(currentItemIndex)
        }
    }
    val currentVisible by remember {
        derivedStateOf {
            val target = currentItemIndexState.value
            val info = listState.layoutInfo
            // Before the first layout pass nothing is visible yet; do not offer a jump then.
            info.totalItemsCount == 0 || info.visibleItemsInfo.any { it.index == target }
        }
    }
    val showJump = stepItems.isNotEmpty() && !currentVisible

    fun primaryTap() {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        engine.primaryTap()
    }

    fun leave() {
        if (state.isActive) showEndSheet = true else onBack()
    }

    BackHandler(enabled = state.isActive) { showEndSheet = true }

    val title = state.workout?.name ?: workout?.name ?: "Workout"

    Scaffold(
        containerColor = ExColors.background,
        contentColor = ExColors.text,
        topBar = {
            ExTopBar(
                title = title,
                onBack = { leave() },
                actions = {
                    TextButton(
                        onClick = { repository.updateSettings { it.copy(chimesMuted = !it.chimesMuted) } },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text(
                            text = if (settings.chimesMuted) "Unmute" else "Mute",
                            color = if (settings.chimesMuted) ExColors.paused else ExColors.text,
                        )
                    }
                    TextButton(
                        onClick = { repository.updateSettings { it.copy(speechEnabled = !it.speechEnabled) } },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text(
                            text = if (settings.speechEnabled) "Voice on" else "Voice off",
                            color = if (settings.speechEnabled) ExColors.text else ExColors.textDim,
                        )
                    }
                    IconButton(onClick = { showEndSheet = true }, enabled = state.isActive) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Reset")
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            containerColor = ExColors.surfaceHigh,
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Edit workout",
                                        color = if (state.isActive) ExColors.textDim else ExColors.text,
                                    )
                                },
                                enabled = !state.isActive,
                                onClick = {
                                    menuOpen = false
                                    onEditWorkout(workoutId)
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Workout notes",
                                        color = if (hasWorkoutNotes) ExColors.text else ExColors.textDim,
                                    )
                                },
                                enabled = hasWorkoutNotes,
                                onClick = {
                                    menuOpen = false
                                    showWorkoutNotes = true
                                },
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            ControlBar(
                state = state,
                onBackStep = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    engine.back()
                },
                onPrimary = { primaryTap() },
                onSkip = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    engine.skip()
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (otherWorkoutRunning) {
                Text(
                    text = "${state.workout?.name} is still running. Use Reset to end it before starting ${workout?.name ?: "this workout"}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.paused,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ExColors.surface)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            SessionHeader(
                state = state,
                notesExpanded = notesExpanded,
                onToggleNotes = { notesExpanded = !notesExpanded },
                workoutNotesExpanded = workoutNotesExpanded,
                onToggleWorkoutNotes = { workoutNotesExpanded = !workoutNotesExpanded },
                onOpenMedia = { viewing = it },
                noteLabel = noteLabel,
                onNote = {
                    // Read the engine now, not the last frame: the note goes where the workout is.
                    val current = engine.state.value
                    val sessionId = current.sessionId
                    val target = current.noteTarget
                    if (current.isActive && sessionId != null && target != null) {
                        noteEdit = NoteEdit(sessionId, target, current.rounds)
                    }
                },
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (stepItems.isEmpty()) {
                    EmptyState("This workout has no exercises yet.\nUse Edit workout in the menu to add some.")
                } else {
                    StepList(
                        listState = listState,
                        stepItems = stepItems,
                        state = state,
                        details = sessionDetails,
                        onStepClick = { step ->
                            if (state.isCountingDown) engine.pause()
                            editStep = step
                        },
                        onStepLongClick = { step -> jumpStep = step },
                    )
                }
                if (showJump) {
                    AssistChip(
                        onClick = {
                            lastUserScrollAt = 0L
                            scope.launch { listState.scrollToCurrent(currentItemIndex) }
                        },
                        label = { Text("Jump to current") },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = ExColors.surfaceHigh,
                            labelColor = ExColors.text,
                        ),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp),
                    )
                }
            }
        }
    }

    // ---- dialogs and sheets ----

    if (showEndSheet) {
        EndWorkoutSheet(
            onKeepGoing = { showEndSheet = false },
            onEndAndLog = {
                showEndSheet = false
                engine.endSession(keepLog = true)
            },
            onDiscard = {
                showEndSheet = false
                engine.endSession(keepLog = false)
                // The session may have completed on its own while the sheet was sliding away.
                // The engine is then FINISHED (endSession was a no-op) and the completion dialog
                // takes over; leaving now would strand that state with no screen to acknowledge it.
                if (engine.state.value.phase == Phase.IDLE) onBack()
            },
        )
    }

    val finished = state.finishedEntry
    // A note still being written when the workout ended is finished first; the completion screen
    // would otherwise open on top of it.
    if (state.phase == Phase.FINISHED && finished != null && noteEdit == null) {
        CompletionDialog(
            entry = finished,
            details = rememberSessionDetails(finished.id),
            onSaveStepNote = { ref, text -> repository.updateStepNote(finished.id, ref, text) },
            onSave = { notes ->
                repository.updateLogNotes(finished.id, notes)
                engine.acknowledgeFinished()
                onBack()
            },
        )
    }

    jumpStep?.let { step ->
        val place = state.workout?.let { Format.position(it, step) }.orEmpty()
        ConfirmDialog(
            title = "Start from here?",
            text = if (state.isActive) "The workout goes on $place. What is already completed stays marked as done."
                else "The workout starts $place.",
            confirmLabel = "Start",
            onConfirm = {
                jumpStep = null
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                engine.jumpTo(step)
            },
            onDismiss = { jumpStep = null },
        )
    }

    editStep?.let { step ->
        val base = loadedWorkout
        val rowIndex = if (base == null || base.rows.isEmpty()) 0 else step % base.rows.size
        val row = base?.rows?.getOrNull(rowIndex)
        if (base != null && row != null) {
            RowEditSheet(
                row = row,
                title = if (row.isRest) "Edit rest" else "Edit exercise ${base.exerciseNumber(rowIndex)}/${base.exerciseCount}",
                onDismiss = { editStep = null },
                onSave = { edited ->
                    val updatedRows = base.rows.mapIndexed { i, r -> if (i == rowIndex) edited.copy(id = r.id) else r }
                    val saved = repository.saveWorkout(base.copy(rows = updatedRows))
                    engine.updateWorkout(saved)
                    editStep = null
                },
                // Structural edits are blocked while a session runs.
                onDelete = if (state.isActive) null else {
                    {
                        val remaining = base.rows.filterIndexed { i, _ -> i != rowIndex }
                        val saved = repository.saveWorkout(base.copy(rows = remaining))
                        engine.updateWorkout(saved)
                        editStep = null
                    }
                },
            )
        }
    }

    viewing?.let { media ->
        MediaViewer(media = media, onDismiss = { viewing = null })
    }

    noteEdit?.let { edit ->
        NoteEditDialog(
            target = edit.ref,
            rounds = edit.rounds,
            initialText = allDetails[edit.sessionId]?.note(edit.ref.key)?.text.orEmpty(),
            onSave = { text ->
                noteEdit = null
                // A session discarded meanwhile has no log entry left to hold the note.
                if (repository.findLog(edit.sessionId) != null) {
                    repository.updateStepNote(edit.sessionId, edit.ref, text)
                }
            },
            onDismiss = { noteEdit = null },
        )
    }

    if (showWorkoutNotes) {
        AlertDialog(
            onDismissRequest = { showWorkoutNotes = false },
            title = { Text("Workout notes") },
            text = {
                Text(
                    text = workoutNotes,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { showWorkoutNotes = false }) { Text("Close") }
            },
        )
    }
}

// ---- header ----

@Composable
private fun SessionHeader(
    state: SessionState,
    notesExpanded: Boolean,
    onToggleNotes: () -> Unit,
    workoutNotesExpanded: Boolean,
    onToggleWorkoutNotes: () -> Unit,
    onOpenMedia: (RowMedia) -> Unit,
    /** Text of the Note button; null hides it. */
    noteLabel: String?,
    onNote: () -> Unit,
) {
    val accent = phaseColor(state)
    val upNext = state.phase == Phase.LEAD_IN || state.phase == Phase.REST
    // Name, notes and picture belong to one exercise: the first one before Start, the one coming
    // up during a lead-in or rest, and the running one during an exercise.
    val exercise = state.exerciseRow.takeIf { state.phase != Phase.FINISHED }
    val name = if (state.phase == Phase.FINISHED) state.workout?.name.orEmpty() else exercise?.name.orEmpty()
    val notes = exercise?.notes.orEmpty()
    val media = exercise?.media
    val restNotes = if (state.phase == Phase.REST) state.currentRow?.notes.orEmpty() else ""
    val workoutNotes = if (state.phase == Phase.IDLE) state.workout?.notes.orEmpty() else ""

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val counter = buildString {
            append(Format.counter(state))
            Format.roundLabel(state)?.let { append(" · ").append(it) }
        }
        Text(counter, style = MaterialTheme.typography.titleMedium, color = ExColors.textDim)

        if (state.paused && state.isActive) {
            val blink = rememberInfiniteTransition(label = "paused")
            val alpha by blink.animateFloat(
                initialValue = 1f,
                targetValue = 0.25f,
                animationSpec = infiniteRepeatable(tween(durationMillis = 550), RepeatMode.Reverse),
                label = "pausedAlpha",
            )
            Text(
                text = "PAUSED",
                style = MaterialTheme.typography.titleLarge,
                color = ExColors.paused,
                letterSpacing = 2.sp,
                modifier = Modifier.alpha(alpha),
            )
        } else {
            Text(
                text = phaseLabel(state),
                style = MaterialTheme.typography.titleLarge,
                color = accent,
                letterSpacing = 2.sp,
            )
        }

        val clock = clockText(state)
        val clockStyle = if (clock.length > 5) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displayLarge
        Text(
            text = clock,
            style = clockStyle.copy(fontFeatureSettings = "tnum"),
            color = accent,
            maxLines = 1,
            softWrap = false,
        )

        if (restNotes.isNotBlank()) {
            Text(
                text = restNotes,
                style = MaterialTheme.typography.bodyLarge,
                color = accent,
                textAlign = TextAlign.Center,
                maxLines = if (notesExpanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(bottom = 6.dp)
                    .clickable(onClick = onToggleNotes),
            )
        }
        if (upNext) {
            Text("UP NEXT", style = MaterialTheme.typography.labelLarge, color = ExColors.textDim, letterSpacing = 2.sp)
        }
        Text(
            text = name,
            style = MaterialTheme.typography.headlineLarge,
            color = ExColors.text,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (notes.isNotBlank()) {
            Text(
                text = notes,
                style = MaterialTheme.typography.bodyLarge,
                color = ExColors.text,
                textAlign = TextAlign.Center,
                maxLines = if (notesExpanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable(onClick = onToggleNotes),
            )
        }
        if (media != null) {
            MediaThumbnail(
                media = media,
                onClick = { onOpenMedia(media) },
                modifier = Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth()
                    .height(150.dp),
            )
        }
        val secondary = secondaryLine(state)
        if (secondary.isNotEmpty()) {
            Text(
                text = secondary,
                style = MaterialTheme.typography.bodyMedium,
                color = ExColors.textDim,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (noteLabel != null) {
            Button(
                onClick = onNote,
                colors = ButtonDefaults.buttonColors(containerColor = ExColors.surfaceHigh, contentColor = ExColors.text),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = noteLabel,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (workoutNotes.isNotBlank()) {
            Text(
                text = workoutNotes,
                style = MaterialTheme.typography.bodyMedium,
                color = ExColors.textDim,
                textAlign = TextAlign.Center,
                maxLines = if (workoutNotesExpanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .clickable(onClick = onToggleWorkoutNotes),
            )
        }
    }
}

private fun phaseLabel(state: SessionState): String = when (state.phase) {
    Phase.IDLE -> "READY"
    Phase.LEAD_IN -> "GET READY"
    // The exercise is being announced: the GO chime and the clock follow the announcement.
    Phase.EXERCISE -> if (state.announcing) "GET READY" else if (state.isUntimedExercise) "UNTIL DONE" else "GO"
    Phase.REST -> "REST"
    Phase.FINISHED -> "DONE"
}

private fun phaseColor(state: SessionState): Color = when {
    state.paused && state.isActive -> ExColors.paused
    state.phase == Phase.EXERCISE && state.announcing -> ExColors.waiting
    state.phase == Phase.EXERCISE -> ExColors.go
    // A rest without a length goes on until the user taps.
    state.phase == Phase.LEAD_IN || state.isUntimedRest -> ExColors.waiting
    state.phase == Phase.REST -> ExColors.rest
    else -> ExColors.text
}

private fun clockText(state: SessionState): String = when (state.phase) {
    Phase.IDLE -> state.exerciseRow?.durationSec?.takeIf { it > 0 }?.let { Format.clock(it) } ?: "0:00"
    Phase.FINISHED -> Format.elapsed(state.totalElapsedMs)
    else -> state.remainingMs?.let { Format.countdown(it) } ?: Format.elapsed(state.phaseElapsedMs)
}

private fun secondaryLine(state: SessionState): String = when (state.phase) {
    Phase.IDLE -> state.workout?.takeIf { it.exerciseCount > 0 }?.let(Format::workoutSummary).orEmpty()
    Phase.FINISHED -> "Elapsed ${Format.elapsed(state.totalElapsedMs)}"
    else -> "Elapsed ${Format.elapsed(state.totalElapsedMs)} · ~${Format.shortDuration(state.estimatedRemainingSec())} left"
}

/**
 * The Note button's text, or null while there is nothing to note (no session, or before the
 * first exercise starts). "Note" while the exercise on screen is the one noted; between
 * exercises the screen shows the next one, so the button names the one just finished.
 */
private fun noteButtonLabel(state: SessionState): String? {
    val target = state.noteTarget ?: return null
    if (!state.isActive || state.sessionId == null) return null
    val onScreen = state.phase == Phase.EXERCISE && !state.announcing &&
        state.currentRow?.id == target.rowId && state.round + 1 == target.round
    return if (onScreen) "Note" else "Note · ${target.rowName}"
}

// ---- step list ----

private sealed class StepItem(val key: String) {
    class RoundHeader(val round: Int) : StepItem("round-$round")
    class Step(val index: Int, val rowIndex: Int) : StepItem("step-$index")
}

/** Every step the session runs, exercises and rests alike, under a header per round when there are several. */
private fun buildStepItems(rowCount: Int, rounds: Int, totalSteps: Int): List<StepItem> {
    val items = ArrayList<StepItem>(totalSteps + rounds)
    for (step in 0 until totalSteps) {
        if (rounds > 1 && step % rowCount == 0) items += StepItem.RoundHeader(step / rowCount)
        items += StepItem.Step(step, step % rowCount)
    }
    return items
}

/** Position of [step]'s item in the list built by [buildStepItems] (round headers shift it). */
private fun stepItemIndex(step: Int, rowCount: Int, rounds: Int): Int = when {
    rowCount <= 0 -> 0
    rounds > 1 -> step + step / rowCount + 1
    else -> step
}

/** Bring the current step into view with the item above it for context. */
private suspend fun LazyListState.scrollToCurrent(itemIndex: Int) {
    animateScrollToItem((itemIndex - 1).coerceAtLeast(0))
}

@Composable
private fun StepList(
    listState: LazyListState,
    stepItems: List<StepItem>,
    state: SessionState,
    /** The session's details, for a one-line preview of each step's session note. */
    details: SessionDetails?,
    onStepClick: (step: Int) -> Unit,
    onStepLongClick: (step: Int) -> Unit,
) {
    val accent = phaseColor(state)
    val highlightCurrent = state.phase != Phase.FINISHED
    val rowCount = state.rows.size.coerceAtLeast(1)
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 64.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(stepItems, key = { it.key }) { item ->
            when (item) {
                is StepItem.RoundHeader -> Text(
                    text = "Round ${item.round + 1}",
                    style = MaterialTheme.typography.titleMedium,
                    color = ExColors.textDim,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                )
                is StepItem.Step -> {
                    val row = state.rows.getOrNull(item.rowIndex) ?: return@items
                    val sessionNote = details?.note(StepKey(item.index / rowCount + 1, row.id))?.text.orEmpty()
                    StepRow(
                        number = state.workout?.exerciseNumber(item.rowIndex) ?: 0,
                        row = row,
                        sessionNote = notePreview(sessionNote),
                        isCurrent = highlightCurrent && item.index == state.stepIndex,
                        isCompleted = item.index in state.completedSteps,
                        accent = if (state.phase == Phase.IDLE) ExColors.waiting else accent,
                        onClick = { onStepClick(item.index) },
                        onLongClick = { onStepLongClick(item.index) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StepRow(
    /** 1-based position among the exercises; not shown for a rest. */
    number: Int,
    row: WorkoutRow,
    /** First line of this step's session note, or blank. */
    sessionNote: String,
    isCurrent: Boolean,
    isCompleted: Boolean,
    accent: Color,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val dimmed = isCompleted && !isCurrent
    val background = if (isCurrent) ExColors.surfaceHigh else ExColors.surface
    val titleColor = if (dimmed) ExColors.done else if (row.isRest) ExColors.rest else ExColors.text
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (dimmed) 0.65f else 1f)
            .clip(shape)
            .background(background, shape)
            .then(if (isCurrent) Modifier.border(2.dp, accent, shape) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = if (row.isRest) 8.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = if (row.isRest) "${row.name} · ${Format.rowDuration(row)}" else "$number. ${row.name}",
                style = MaterialTheme.typography.titleMedium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!row.isRest) {
                Text(
                    text = Format.rowDuration(row),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.textDim,
                )
            }
            if (sessionNote.isNotBlank()) {
                Text(
                    text = "Note: $sessionNote",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isCompleted) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Filled.Check, contentDescription = "Completed", tint = ExColors.go)
        }
    }
}

// ---- bottom bar ----

@Composable
private fun ControlBar(
    state: SessionState,
    onBackStep: () -> Unit,
    onPrimary: () -> Unit,
    onSkip: () -> Unit,
) {
    val paused = state.paused && state.isActive
    val primaryEnabled = when (state.phase) {
        Phase.IDLE -> state.totalSteps > 0
        Phase.FINISHED -> false
        else -> true
    }
    val primaryContainer = when {
        paused -> ExColors.paused
        state.isUntimedRest -> ExColors.waiting
        else -> ExColors.go
    }
    val shape = RoundedCornerShape(20.dp)
    val sideColors = ButtonDefaults.outlinedButtonColors(contentColor = ExColors.text, disabledContentColor = ExColors.textDim)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(ExColors.background)
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = onBackStep,
            enabled = state.isActive,
            shape = shape,
            colors = sideColors,
            contentPadding = PaddingValues(4.dp),
            modifier = Modifier
                .width(84.dp)
                .height(96.dp),
        ) {
            Text("Back", style = MaterialTheme.typography.titleLarge)
        }
        Button(
            onClick = onPrimary,
            enabled = primaryEnabled,
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = primaryContainer,
                contentColor = ExColors.background,
                disabledContainerColor = ExColors.surfaceHigh,
                disabledContentColor = ExColors.textDim,
            ),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier
                .weight(1f)
                .height(96.dp),
        ) {
            Text(
                text = primaryLabel(state),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
            )
        }
        OutlinedButton(
            onClick = onSkip,
            enabled = state.isActive,
            shape = shape,
            colors = sideColors,
            contentPadding = PaddingValues(4.dp),
            modifier = Modifier
                .width(84.dp)
                .height(96.dp),
        ) {
            Text("Skip", style = MaterialTheme.typography.titleLarge)
        }
    }
}

private fun primaryLabel(state: SessionState): String = when (state.phase) {
    Phase.IDLE -> "START"
    Phase.FINISHED -> "FINISHED"
    Phase.LEAD_IN, Phase.EXERCISE, Phase.REST -> when {
        state.paused -> "RESUME"
        state.announcing -> "START NOW"
        state.isUntimedExercise -> "DONE"
        state.isUntimedRest -> "START NEXT"
        else -> "PAUSE"
    }
}
