package com.exertrack.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.exertrack.app.data.LogEntry
import com.exertrack.app.data.SessionStatus
import com.exertrack.app.data.StepRef
import com.exertrack.app.ui.theme.ExColors
import kotlinx.coroutines.launch

/** "End workout?" sheet: Keep going / End and log / Discard. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EndWorkoutSheet(
    onKeepGoing: () -> Unit,
    onEndAndLog: () -> Unit,
    onDiscard: () -> Unit,
): Unit {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    // Slide the sheet away before handing the choice back, so the dismissal animates.
    fun choose(action: () -> Unit) {
        scope.launch { sheetState.hide() }.invokeOnCompletion { cause -> if (cause == null) action() }
    }

    ModalBottomSheet(
        onDismissRequest = onKeepGoing,
        sheetState = sheetState,
        containerColor = ExColors.surface,
        contentColor = ExColors.text,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("End workout?", style = MaterialTheme.typography.headlineMedium, color = ExColors.text)
            Text(
                text = "End and log keeps a log entry with what you completed; Discard deletes it.",
                style = MaterialTheme.typography.bodyMedium,
                color = ExColors.textDim,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = { choose(onKeepGoing) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
            ) {
                Text("Keep going", style = MaterialTheme.typography.titleLarge)
            }
            OutlinedButton(
                onClick = { choose(onEndAndLog) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ExColors.text),
            ) {
                Text("End and log", style = MaterialTheme.typography.titleLarge)
            }
            TextButton(
                onClick = { choose(onDiscard) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text("Discard", style = MaterialTheme.typography.titleLarge, color = ExColors.danger)
            }
        }
    }
}

/**
 * Shown over the whole screen when the engine is FINISHED: completed or stopped, the workout,
 * elapsed / active time and exercises, the session notes field, then the session's exercise notes
 * (tap one to add or edit its note). [details] are the session's details; [onSaveStepNote]
 * stores an exercise note right away, while the session notes are kept by [onSave].
 */
@Composable
fun CompletionDialog(
    entry: LogEntry,
    details: LoadedDetails,
    onSaveStepNote: (ref: StepRef, text: String) -> Unit,
    onSave: (notes: String) -> Unit,
): Unit {
    var notes by rememberSaveable(entry.id) { mutableStateOf(entry.notes) }
    var noteEdit by rememberSaveable(entry.id, stateSaver = NoteEditSaver) { mutableStateOf<NoteEdit?>(null) }
    val title = if (entry.status == SessionStatus.COMPLETED) "Workout complete" else "Workout stopped"
    val sessionDetails = details.details
    val steps = remember(sessionDetails) { sessionDetails?.exerciseSteps().orEmpty() }
    val summary = "Elapsed ${Format.clock(entry.elapsedSec)} · Active ${Format.active(entry)} · " +
        "${entry.completedSteps}/${entry.totalSteps} exercises"

    // The session's log entry is waiting for its notes: the only way out is Save.
    FullScreenDialog(onDismissRequest = {}, dismissOnBack = false) {
        Column(Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "summary") {
                    Column(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(title, style = MaterialTheme.typography.headlineMedium, color = ExColors.text)
                        Text(
                            text = entry.workoutName,
                            style = MaterialTheme.typography.titleLarge,
                            color = ExColors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(summary, style = MaterialTheme.typography.bodyLarge, color = ExColors.textDim)
                    }
                }
                item(key = "notes") {
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("Notes") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
                }
                when {
                    sessionDetails != null -> exerciseNoteItems(steps, sessionDetails, entry.rounds) { ref ->
                        noteEdit = NoteEdit(entry.id, ref, entry.rounds)
                    }
                    details.loaded -> item(key = "no-details") {
                        DimLine("No step-by-step record for this workout.")
                    }
                }
            }
            Button(
                onClick = { onSave(notes) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)
                    .height(60.dp),
            ) {
                Text("Save", style = MaterialTheme.typography.titleLarge)
            }
        }

        noteEdit?.let { edit ->
            NoteEditDialog(
                target = edit.ref,
                rounds = edit.rounds,
                initialText = sessionDetails?.note(edit.ref.key)?.text.orEmpty(),
                onSave = { text ->
                    noteEdit = null
                    onSaveStepNote(edit.ref, text)
                },
                onDismiss = { noteEdit = null },
            )
        }
    }
}
