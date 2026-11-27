package com.exertrack.app.ui

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.exertrack.app.AppGraph
import com.exertrack.app.data.SessionDetails
import com.exertrack.app.data.StepNote
import com.exertrack.app.data.StepRef
import com.exertrack.app.ui.theme.ExColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Pieces shared by the screens that show and edit a session's exercise notes. */

/**
 * An exercise note being edited: the session and the (round, exercise) it goes to, fixed when
 * the editor opens, so a workout that moves on (or finishes) underneath never redirects it.
 * [rounds] is the workout's round count, for the editor's title.
 */
data class NoteEdit(val sessionId: String, val ref: StepRef, val rounds: Int)

/** Keeps an open note editor across a configuration change or process restart. */
val NoteEditSaver = listSaver<NoteEdit?, String>(
    save = { edit ->
        if (edit == null) emptyList()
        else listOf(
            edit.sessionId,
            edit.ref.round.toString(),
            edit.ref.rowId,
            edit.ref.rowName,
            edit.ref.rowNumber.toString(),
            edit.rounds.toString(),
        )
    },
    restore = { saved ->
        if (saved.size < 6) null
        else runCatching {
            NoteEdit(
                sessionId = saved[0],
                ref = StepRef(round = saved[1].toInt(), rowId = saved[2], rowName = saved[3], rowNumber = saved[4].toInt()),
                rounds = saved[5].toInt(),
            )
        }.getOrNull()
    },
)

/** "Note · Push-ups", plus " · Round 2 of 3" when the workout has more than one round. */
fun noteTitle(ref: StepRef, rounds: Int): String =
    if (rounds > 1) "Note · ${ref.rowName} · Round ${ref.round} of $rounds" else "Note · ${ref.rowName}"

/** First non-blank line of a note, trimmed, for one-line previews. */
fun notePreview(text: String): String =
    text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""

/** A session's details as a screen shows them. [loaded] is false while its file is still being read. */
class LoadedDetails(val details: SessionDetails?, val loaded: Boolean)

/**
 * The details of session [sessionId], read from their file off the main thread when they are
 * not in memory yet, and kept current as notes are edited or a running session saves its
 * timeline. Sessions logged before timelines existed have none: details null, loaded true.
 */
@Composable
fun rememberSessionDetails(sessionId: String): LoadedDetails {
    val repository = AppGraph.repository
    val all by repository.details.collectAsState()
    var looked by remember(sessionId) { mutableStateOf(false) }
    LaunchedEffect(sessionId) {
        withContext(Dispatchers.IO) { repository.findDetails(sessionId) }
        looked = true
    }
    val details = all[sessionId]
    return LoadedDetails(details, loaded = looked || details != null)
}

/**
 * A dialog covering the whole screen, edge to edge, with its content kept clear of the system
 * bars and the keyboard. With [dismissOnBack] false the system back does nothing, so the
 * content must offer its own way out.
 */
@Composable
fun FullScreenDialog(
    onDismissRequest: () -> Unit,
    dismissOnBack: Boolean = true,
    content: @Composable () -> Unit,
): Unit {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = dismissOnBack,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        CoverWholeDisplay()
        BackHandler(enabled = dismissOnBack, onBack = onDismissRequest)
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = ExColors.background,
            contentColor = ExColors.text,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding(),
            ) {
                content()
            }
        }
    }
}

/**
 * Called inside a [Dialog]'s content: let its window cover the whole display, system bars
 * included, and resize (rather than pan) for the keyboard.
 *
 * A dialog window is fitted between the status and navigation bars by default, but Compose lays
 * out a `usePlatformDefaultWidth = false` dialog's content at the full display height, so the
 * bottom of the content (a Save button) would fall off the end of the window. Covering the
 * whole display makes the two agree; the content's `systemBarsPadding` / `imePadding` then keep
 * it clear of the bars and the keyboard.
 */
@Composable
private fun CoverWholeDisplay(): Unit {
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        val attrs = window.attributes
        val adjustMask = WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        val resize = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        val cutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        if (attrs.fitInsetsTypes == 0 &&
            attrs.layoutInDisplayCutoutMode == cutout &&
            attrs.softInputMode and adjustMask == resize
        ) {
            return@SideEffect
        }
        attrs.fitInsetsTypes = 0
        attrs.layoutInDisplayCutoutMode = cutout
        attrs.softInputMode = (attrs.softInputMode and adjustMask.inv()) or resize
        window.attributes = attrs
    }
}

/**
 * Edit the session note on one exercise in one round ([target]). Opens with the keyboard up on
 * a field prefilled with [initialText]; Save hands back the text (blank removes the note).
 */
@Composable
fun NoteEditDialog(
    target: StepRef,
    rounds: Int,
    initialText: String,
    onSave: (text: String) -> Unit,
    onDismiss: () -> Unit,
): Unit {
    var value by rememberSaveable(target.round, target.rowId, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialText, selection = TextRange(initialText.length)))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        // A stray tap beside the dialog mid-workout must not throw away what was typed.
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(noteTitle(target, rounds), maxLines = 3, overflow = TextOverflow.Ellipsis) },
        text = { NoteField(value = value, onValueChange = { value = it }) },
        confirmButton = {
            TextButton(onClick = { onSave(value.text) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The note editor's text field; takes focus and opens the keyboard when it appears. */
@Composable
private fun NoteField(value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        // Give the dialog window a moment to take focus, or the keyboard may stay closed.
        delay(150)
        runCatching { focusRequester.requestFocus() }
        keyboard?.show()
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text("Note") },
        minLines = 4,
        maxLines = 8,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester),
    )
}

/** A section title inside the completion and log detail lists. */
@Composable
fun DetailSectionHeader(text: String, modifier: Modifier = Modifier): Unit {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = ExColors.textDim,
        modifier = modifier.padding(start = 4.dp, top = 16.dp, bottom = 2.dp),
    )
}

/** A quiet explanatory line, e.g. for a session with nothing to list. */
@Composable
fun DimLine(text: String, modifier: Modifier = Modifier): Unit {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = ExColors.textDim,
        modifier = modifier.padding(horizontal = 4.dp, vertical = 4.dp),
    )
}

/**
 * The "Exercise notes" section as list items: every exercise in [steps] (usually
 * [SessionDetails.exerciseSteps]) with its note from [details], or a dim "Add a note".
 * Tapping a row calls [onEdit] with that exercise.
 */
fun LazyListScope.exerciseNoteItems(
    steps: List<StepRef>,
    details: SessionDetails,
    rounds: Int,
    onEdit: (StepRef) -> Unit,
) {
    item(key = "exercise-notes-header") { DetailSectionHeader("Exercise notes") }
    if (steps.isEmpty()) {
        item(key = "exercise-notes-empty") { DimLine("No exercises ran in this session.") }
        return
    }
    items(count = steps.size, key = { "exercise-note:${steps[it].round}:${steps[it].rowId}" }) { index ->
        val ref = steps[index]
        ExerciseNoteRow(
            ref = ref,
            note = details.note(ref.key),
            rounds = rounds,
            onClick = { onEdit(ref) },
        )
    }
}

/** One exercise of a session: "Round 2 · 3. Squats" and its note (or a dim "Add a note"). */
@Composable
fun ExerciseNoteRow(
    ref: StepRef,
    note: StepNote?,
    rounds: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
): Unit {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ExColors.surface, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = Format.stepLabel(ref, rounds),
                style = MaterialTheme.typography.titleMedium,
                color = ExColors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val text = note?.text.orEmpty()
            if (text.isNotBlank()) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.text,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = "Add a note",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ExColors.textDim,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Filled.Edit,
            contentDescription = "Edit note",
            tint = ExColors.textDim,
            modifier = Modifier.size(20.dp),
        )
    }
}
