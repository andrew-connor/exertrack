# Exertrack design

Personal Android interval-workout timer. Kotlin + Jetpack Compose, single activity, no third-party
runtime libraries (AndroidX and kotlinx-coroutines only). Package `com.exertrack.app`. minSdk 34,
target/compile 36. Storage is JSON files in app-private storage. The active workout runs in a
foreground service so chimes fire with the screen off.

## Concepts

- **Workout**: a name, a list of **rows** (exercises and rests), a `rounds` count (the whole row
  list is repeated `rounds` times), and a `leadInSec` "get ready" countdown.
- **Row** (`WorkoutRow`): an exercise or a rest (`isRest`). Rows run in list order and each one
  rolls straight into the next, whatever it is; there is no rest unless a row says so. Both kinds
  have a `durationSec` (null = open-ended: an exercise ends when the user taps Done, a rest when
  they tap Start next) and `notes` (free text, shown while an exercise is coming up or running and
  while a rest is running). An exercise also has a `name` and an optional `media` (one photo or
  video, shown with its notes). A rest is always named "Rest", and any row named exactly that (in
  any case, without a photo or video) is a rest, so the name means the same in a spreadsheet and in
  the app. A duration of 0 is normalised to null everywhere.
- **Triggers** (`data/Triggers.kt`): how rests were written before they were rows. Each exercise
  carried the number of seconds until the next one, or blank for "wait for a tap". Workouts,
  backups and spreadsheets from then still read: N seconds becomes a rest of N seconds after the
  exercise, blank or 0 a rest without a duration, and 1 second, which was the only way to say "go
  straight on", no rest at all. The last row's trigger was only used between rounds, so it becomes
  a rest only when the workout has more than one.
- **Workout notes**: free text about the workout as a whole (`Workout.notes`), edited in the
  editor, shown on the timer screen before Start and reachable from its menu during a session.
- **Step**: one (round, row) pair, exercise or rest. `rowIndex = stepIndex % rows.size`, `round =
  stepIndex / rows.size` (0-based). `stepIndex` runs from 0 to `totalSteps - 1`, where `totalSteps`
  is `rows.size * rounds` less the rests at the very end, which nothing follows: a rest at the end
  of the list runs between rounds only, and not at all in a single round. A workout without an
  exercise has no steps and cannot be started.
- **Counting**: only exercises are numbered and counted. The counter on screen reads
  `"{exercise number}/{exercise count}"` (during a rest: of the exercise that comes next) plus
  `"Round {n} of {rounds}"` when rounds > 1. The log's `completedSteps / totalSteps` are exercises
  over all rounds, as they were before rests were rows.
- **Session**: one run of a workout. Every started session gets a log entry immediately
  (status `IN_PROGRESS`) that is updated on every transition and closed with `COMPLETED`,
  `STOPPED` (user ended early and kept the log) or `INTERRUPTED` (process died and the user
  discarded the resume offer).
- **Session details** (`SessionDetails`, one file per session beside the log): the session's
  **timeline** and its **exercise notes**. Sessions logged before this existed have no details and
  are shown, exported and backed up exactly as before.
- **Timeline**: one `Segment` per stretch of the session, in start order: Get ready, Announcement,
  Exercise, Rest, Paused, App closed. Each records the step and the row it belongs to (`StepRef`:
  round, row id, name and position among the exercises at the time, 0 for a rest; a get-ready and an
  announcement belong to the step they lead into, a pause to the step it interrupted), its time of
  day, planned length (countdowns only), actual length with pauses left out, time paused inside it,
  and how it ended (Time up, Done, Skipped, Back, Start from here, Tapped, Finished speaking, Speech
  timed out, Paused, Resumed, Workout edited, Ended workout, App closed, Reopened). An untimed
  exercise's stopwatch time is its Exercise segment's actual length. In sessions from before rests
  were rows, a rest belongs to the exercise it leads into, and the time before a manual start is a
  Waiting segment.
- **Exercise note**: the user's note on one exercise in one round of one session (`StepNote`, keyed
  by round + row id so it survives a mid-session reorder), separate from the row's planning notes.

## Engine state machine (`engine/WorkoutEngine.kt`)

Phases: `IDLE`, `LEAD_IN`, `EXERCISE`, `REST`, `FINISHED`. A boolean `paused` applies to whatever
counts down: `LEAD_IN` and a timed `EXERCISE` or `REST`. `stepIndex` always points at the step that
is running (`EXERCISE`, `REST`) or about to run (`LEAD_IN`).

| Phase | Clock | Big button label | Primary tap | Skip | Back |
|---|---|---|---|---|---|
| IDLE | shows the first exercise's duration, static | START | start a session at step 0 | - | - |
| LEAD_IN | countdown leadInSec | PAUSE / RESUME | pause / resume | start the exercise now | previous step |
| EXERCISE timed | countdown durationSec | PAUSE / RESUME | pause / resume | complete the step | previous step |
| EXERCISE untimed | count-up | DONE | complete the step | complete the step | previous step |
| REST timed | countdown durationSec | PAUSE / RESUME | pause / resume | complete the step | previous step |
| REST untimed | count-up | START NEXT | complete the step | complete the step | previous step |
| FINISHED | total elapsed, static | - | nothing | - | - |

Start, Back and `jumpTo(step)` ("Start from here", which starts a session first if IDLE) begin a
step from a standstill: an exercise gets its `LEAD_IN` first (none if leadInSec = 0), a rest begins
at once. Back from step 0 restarts step 0. Skip and Back always leave the new phase running (not
paused).

Completing a step (clock reaches 0, Done, Start next, or Skip) adds `stepIndex` to the set of
completed steps, plays the DONE chime if it was an exercise, and goes straight on:
- it was the last step: `FINISHED`, COMPLETE chime, speak "Workout complete", log entry closed
  as COMPLETED with `finishedAt = now`.
- the next row is a rest: `REST`.
- the next row is an exercise: `EXERCISE`, without a lead-in.

The GO chime plays at every exercise start however it was reached, so one sound always means "go".
When one exercise follows another with speech off, the DONE chime is left out: both would sound at
the same moment, and GO alone says both.

Warning ticks: a short TICK sound when the displayed remaining seconds change to 3, 2 and 1 in any
countdown phase (suppressed while paused, and never in the first second of a phase).

Speech (only when `Settings.speechEnabled`):
- LEAD_IN start: `"{name}, {duration}"` (duration spoken as "40 seconds", "1 minute 30 seconds",
  or "until done" for untimed exercises), interrupting anything queued.
- REST start: `"Rest, {duration}. Next: {name}, {duration}."`, or for an untimed rest
  `"Rest. Next: {name}, {duration}. Tap when ready."`
- EXERCISE start without a lead-in: `"{name}, {duration}"`, unless it follows a rest of 15 s or less
  that ran out by itself; what that rest announced was recent enough.
- FINISHED: `"Workout complete"`. Nothing is spoken on pause or resume.

Announcement hold: a countdown never starts while its announcement is playing. LEAD_IN, a timed
REST and an announced EXERCISE are entered with the clock held at its full value
(`SessionState.announcing`) until the speech engine reports the utterance done; the GO chime of a
held exercise plays at that moment. An untimed rest counts up from the start, so nothing is held. A
tap during the hold stops the announcement and starts the clock; pausing during the hold
keeps the pending GO chime for the resume; a hold releases by itself after 8 s if the engine never
reports back. With speech disabled or muted nothing is held.

Input hygiene: a primary tap is ignored within 600 ms after the button changed its meaning by itself
(a clock or an announcement ran out), so a pause tap does not become an advance when the state flips
under the thumb, and within 600 ms after the tap that started the session or ended an untimed step,
so a double tap does not end the next one too. Skip, Back, Reset and End are deliberate controls
(confirmed or long-pressed in the UI).

Live edits (`updateWorkout`): the engine swaps in the new `Workout` object. If the running row's
duration (or the lead-in) changed, `remaining = newDuration - elapsedInPhase`; if that is <= 0 the
step completes immediately (a lead-in starts its exercise). If a timed row became untimed, switch to
count-up. Renaming the running exercise to "Rest" makes it a rest, which starts over as one; when
that leaves no exercise at all, the session ends and is kept in the log as it was. Structural edits
(add/delete/reorder rows, rounds) are blocked by the UI while a session is in progress.

Timing: countdown phases store a deadline in `SystemClock.elapsedRealtime()`. A 100 ms ticker
coroutine runs only while a countdown is running. Displayed remaining seconds are
`ceil(remainingMs / 1000)`. Total elapsed is wall-clock since session start including pauses;
`pausedMs` accumulates separately (logged as `pausedSec` to the nearest second, like the
timeline's pause segments). Estimated remaining = sum of the durations of the exercises and rests
still ahead (current phase's remaining used for the current clock).

Persistence: a `SessionSnapshot` is written on every transition, pause/resume, and at least every
5 seconds while a clock runs; cleared when the session ends. On launch with a snapshot present the
UI offers "Resume {workout}?" with the exercise it was at / "Discard". Resume restores the state
**paused** with the saved remaining time. Discard closes the log entry as INTERRUPTED, which also
happens without asking when there is nothing to go back to: the workout is gone or has no exercise,
or the snapshot is from before rests were rows, when steps were counted without them.

Timeline (`engine/Timeline.kt`): every public entry point sets the cause the open segment will end
with (`primaryTap` = Done / Tapped, `skip`, `back`, `jumpTo`, the ticker = Time up, `updateWorkout`
= Workout edited, `endSession` = Ended workout). Entering a phase closes whatever is open; the
phase's own segment opens when its clock starts, which is at once unless an announcement holds it
(then an Announcement segment runs first and ends Finished speaking / Tapped / Speech timed out /
Paused / whatever transition cut it short). A pause opens a Paused segment and adds its length to
the segment it interrupted; a pause during an announcement ends the announcement and the phase's
clock starts on resume. Lengths use the monotonic clock, times of day the wall clock. An
announcement that ends the moment it starts (speech unavailable) is not recorded. The timeline,
open segments included, is saved with every snapshot write; after process death the open segments
are closed as App closed at the last save, Resume adds an App closed segment for the gap and the
interrupted phase continues in a new segment planned for what was left, and Discard just closes
them. `SessionState.noteTarget` is the exercise a note made now belongs to: the running exercise,
or between exercises the one that ran last.

Ending: `endSession(keepLog = true)` moves to FINISHED with status STOPPED (the completion dialog
appears with a notes field, same as a full completion). `endSession(keepLog = false)` deletes the
session's log entry and returns to IDLE. `acknowledgeFinished()` returns from FINISHED to IDLE with
the same workout loaded. Reset in the UI = the "End workout?" sheet: Keep going / End and log /
Discard.

## Audio (`audio/`)

- Four synthesized sounds (no asset files) played through `AudioTrack` on `USAGE_MEDIA` /
  `CONTENT_TYPE_SONIFICATION` so they reach Bluetooth earbuds: DONE (one ~400 ms decaying tone),
  GO (two short rising tones), TICK (~60 ms blip), COMPLETE (three ascending tones). Each buffer
  starts with ~150 ms of silence so Bluetooth links do not clip the attack.
- Audio focus: `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` requested before a sound or utterance when
  `Settings.duckOtherAudio` is on, abandoned about 1.5 s after the last one (debounced so a 3-2-1
  count does not pump the music). Never pause other audio; never request Do Not Disturb access.
- Vibration via `VibratorManager`: DONE = one 400 ms pulse, GO = two 120 ms pulses, COMPLETE =
  three pulses, TICK = none. `VibrationMode.ALWAYS` / `WHEN_SILENT` (ringer not normal, or DND
  active, or media volume 0) / `NEVER`.
- Speech via the platform `TextToSpeech`, `USAGE_MEDIA` attributes, warmed up with an empty
  utterance when a session starts. `speak(text, interrupt)` uses QUEUE_FLUSH when interrupt.
- `Settings.chimesMuted` silences sounds and speech but not vibration.

## Foreground service (`service/WorkoutService.kt`)

Started when a session starts, stopped when the engine returns to IDLE or FINISHED. Type
`specialUse`. Holds a partial wake lock only while a countdown is running and not paused. Posts a
low-importance, silent notification: title = the running exercise, or "Next: {name}" during a rest
or lead-in, text = "5/10 · Round 2 of 3 · Rest" style status, a chronometer (count-down for
countdown phases, count-up for untimed exercises and rests, static text when paused), and actions
Pause/Resume (Done, Start next), Skip, End.
End from the notification = `endSession(keepLog = true)`. Tapping the notification opens the app.

## Exercise media (`data/MediaFiles.kt`)

A picked photo or video is copied into `filesDir/media/pending/<uuid>.<ext>` together with a JPEG
preview (`<uuid>.thumb.jpg`, longest side 640 px, EXIF-rotated; a video's preview is a frame one
second in). Saving the row moves both into `filesDir/media/`; cancelling discards them. The
repository sweeps unreferenced files after every workout save, delete and restore, clears the
pending area on startup, and duplicates media files when a workout is duplicated. Media is picked
with the system photo picker (no storage permission). On the timer screen the current or upcoming
exercise's media is shown as a preview card under the notes; tapping opens a full-screen viewer.
Videos never autoplay: the viewer shows the first frame and a play control. Backups are a zip
(`backup.json` plus `media/*`); a plain JSON backup from an earlier version still restores.

## Storage (`data/Repository.kt`)

Files in `context.filesDir`: `workouts.json`, `log.json`, `settings.json`, `session.json`, and
`details/<sessionId>.json` (one per session: timeline + exercise notes; ids that are not plain
UUIDs are hashed into a safe name). Written atomically (temp file + rename) on a single writer
thread; in-memory `StateFlow`s are the source of truth for the UI. Each file is
`{ "schemaVersion": 1, ... }`. Workouts and rows have UUID ids. A sample workout is seeded on first
launch. Deleting a workout never deletes its log entries (the log shows the snapshotted name);
several workouts are deleted with a single write. Deleting a log entry deletes its details.

`workouts.json`, `session.json` and the backup's `backup.json` carry `restRowsVersion: 1`, meaning
that rests are rows. A document without it is from before that, and its triggers are turned into
rests while reading. For `workouts.json` that happens once, on the first start of a version that
knows rest rows: the file as it was is copied to `workouts.before-rest-rows-<yyyyMMdd-HHmmss>.json`
and the converted list is saved in its place. Exercises keep their ids, names, notes and media, so
everything recorded about them still belongs to them.

Details are loaded on demand (`findDetails`, cached in `Repository.details`; `readDetails` for
exports and backups reads without caching). The engine writes only the timeline
(`saveTimeline`); exercise notes are written only through `updateStepNote` (blank removes), and
each write keeps the other half, so a note typed mid-workout is never overwritten by the engine.
`log.json` keeps its original format: the details never go into it, so it stays small and earlier
history is never rewritten.

History is never lost to a file the app cannot read: if `workouts.json`, `log.json` or
`settings.json` fails to parse, or any entry in the workouts or log array is unreadable, the whole
original file is copied to `<name>.unreadable-<yyyyMMdd-HHmmss>.json` before anything can be
written over it (readable entries still load); an unreadable details file is copied aside the same
way, once per run.

## Import (`io/`)

Formats: `.xlsx` (own minimal reader: shared strings, inline strings, numbers, booleans, formula
cached values; every sheet in workbook order) and CSV (BOM stripped, UTF-8 with windows-1252
fallback, delimiter auto-detected among comma/semicolon/tab, RFC 4180 quoting, any line ending).
File type is detected by content (PK zip signature = xlsx), not extension or MIME type.

Table rules (`WorkoutTableParser`): columns by position A-C = name, duration, notes; extra columns
ignored; missing trailing columns blank. A row named "Rest" (any case) is a rest, every other row an
exercise. Row 1 is a header iff its column-B cell is non-blank and does not parse as a duration, or
its column-A cell (lower-cased, trimmed) is one of "exercise", "exercise name", "name". All-blank
rows are skipped. Duration: blank, "0", "-", "untimed", "reps" = untimed; integer seconds; decimals
rounded; "m:ss" and "h:mm:ss"; a number strictly between 0 and 1 is an Excel time fraction
(x 86400) and gets a *warning* ("looks like an Excel time"), as does any duration over 3600 s. A
blank name with any other content, or an unparseable duration, is a blocking *problem* for that row.
Name and notes are trimmed; notes keep internal line breaks.

Sheets with the older trigger column, A-D = name, duration, trigger, notes, are recognised by their
header (column C contains "trigger" or "rest", or column D "note"). Where the header does not settle
it, anything in column D does, or a column C of nothing but numbers and times in a sheet without
rows named Rest. Triggers (blank, "manual", "m", "-", "0" = wait for a tap; a positive number or
m:ss = seconds; anything else is a *problem*) become rests as described under Concepts, with the
rounds of the workout the sheet is imported into. In a sheet that has both, a blank trigger adds
nothing, because its rests are already spelled out.

Import flow (`ImportScreen`): pick a file (ACTION_OPEN_DOCUMENT with `*/*`, persistable read
permission) or receive one via ACTION_SEND/VIEW. Every sheet becomes an item with its number of
exercises and rests and its status, which says so when triggers become rests. For each sheet the
user picks a target: **New workout** (name defaults to the sheet name, or the file name for CSV),
**Replace rows of** an existing workout (default when a workout with the same name exists,
case-insensitive), or **Skip**. Tapping a sheet shows the parsed preview, rests included, with
per-row problems and warnings. Import is enabled when at least one non-skipped sheet has no
problems; sheets with problems or without an exercise are forced to Skip. Replace keeps the workout id, name,
rounds and lead-in, so log history stays linked. The source URI and sheet name are stored on the
workout for the editor's "Re-import from file" action.

## Export

- Workout as CSV in the import layout (header row `Exercise,Duration (s),Notes`; rests are rows
  named Rest; untimed = blank duration).
- Log, **sessions CSV** (UTF-8 with BOM, CRLF, one row per session; columns: date, start_time,
  end_time, elapsed_min, paused_min, active_min, workout, completed, total, rounds, status, notes,
  session_id, workout_id; active = elapsed - paused).
- Log, **details CSV** (same encoding, one row per timeline segment, sessions in log order,
  segments in start order; columns: date, workout, session_start, time, since_start (H:MM:SS from
  the session start), round, exercise_no (blank for a rest), exercise, segment, planned_sec,
  actual_sec, paused_sec (blank on Paused / App closed rows), ended_by, note, session_id). An
  exercise note is written on the last Exercise row of its (round, exercise); a note whose exercise
  never ran gets its own "Note" row. Sessions without details have no rows.
- Log as formatted `.xlsx` with two tabs, Sessions and Details (same columns; bold header, frozen
  top row, autofilter, column widths, real date/time cells, notes wrapped).
- Backup: one zip file (`backup.json` with workouts, log, settings and every session's details,
  plus the referenced media files); restore replaces all data after confirmation and also accepts
  the plain JSON backups of earlier versions. A restore keeps the details already on the phone for
  restored sessions the backup has none for, and removes details of sessions no longer in the log.
- Files are written through ACTION_CREATE_DOCUMENT (Save as) and can also be shared through the
  system share sheet via a `FileProvider` cache file.

## Screens (`ui/`)

Single-activity, hand-rolled back stack (`Screen` sealed class). Dark theme, large type. The activity is
locked to portrait (the timer layout does not fit a phone in landscape). POST_NOTIFICATIONS is requested on
first launch and again whenever a session starts while it is still missing. Text follows the text size set
on the phone, so columns of short text (labels, times, row numbers) take their width from `textWidth`, which
grows with it.

- **Home**: workout cards in the user's own order (press and hold a card and drag it; the
  repository list order is the display order, and files from before manual ordering are sorted
  once by last use then name on first load). Card: name, "10 exercises · 3 rounds · ~24 min", last
  used. Tap = open Active screen in IDLE. Card menu: Edit, Duplicate ("{name} (2)"),
  Rename, Export CSV, Select, Delete (confirm). Top actions: Select, Import, Log, Settings. FAB: New
  workout. **Select** turns the cards into checkboxes: tap to toggle one, press and hold to select
  everything from the card tapped last up to this one, or Select all / Select none in the top bar,
  whose bin deletes the selected workouts after a question that names them (of a long list the first
  five, then "and N more"). Meanwhile there is no card menu, no dragging and no FAB; X or system back
  leaves. The workout of a running session can be neither selected nor deleted.
- **Editor**: name, rounds, lead-in seconds, workout notes; one list of exercise cards, numbered
  "3/12" with add rest/duplicate/delete and a media preview when attached, and low rest cards
  ("Rest · 0:30"; one at the end of the list says when it runs, or that it is not used), all with
  press-and-hold drag reordering (`ui/Reorder.kt`, no library: the dragged card follows the finger,
  rows it passes shift as soon as their centre is crossed, the list auto-scrolls near the edges);
  tap a card to edit it in `RowEditSheet` (an exercise: name, duration, notes, photo or video; a
  rest: duration, notes). FABs Add exercise and Add rest append to the list, a card's Add rest goes
  right after that exercise; a new rest suggests the length of the one above it. The sheet of a new
  row also has "Save and add a rest" / "Save and add another exercise" (from a rest: "Save and add
  an exercise"), which save and open the next sheet. Replace rows from file; Re-import from source
  (when known). Autosaves every change. Structural controls disabled with a hint while a session
  for this workout is in progress.
- **Active**: counter line, phase label (READY / GET READY / GO / UNTIL DONE / REST / PAUSED),
  big clock, exercise name and notes (during a rest: the rest's own notes, then "UP NEXT" and the
  exercise it leads into), secondary line "elapsed · ~remaining"; scrollable step list with an item
  for every exercise (numbered) and every rest ("Rest · 0:30"), round headers when rounds > 1,
  completed steps dimmed and the current one highlighted, that auto-follows the current step unless
  the user scrolled in the last 10 s, with a "jump to current" button when the current step is
  off-screen; tap a step to edit it (pauses any running clock; stays paused on
  close); long-press a step for "Start from here?"; bottom bar Back / big primary button / Skip;
  top bar: mute, speech toggle, Reset (opens the End workout sheet). A Note button on the main
  card (once an exercise has run) opens a note for `noteTarget` ("Note · Push-ups · Round 2 of
  3"); the clock keeps running while typing and the note goes to the session and exercise
  captured when the dialog opened; steps with a session note show a one-line preview in the list.
  Completion surface on FINISHED: title, summary (elapsed, active, exercises), session notes field,
  Save, and an Exercise notes list (every exercise that ran, per round; tap to add or edit). Screen
  kept on while a session is active and `Settings.keepScreenOn`.
- **Import**: as above.
- **Log**: entries newest first with date, workout, completed/total, status, notes preview; filter
  by workout; tap for a full-screen detail: summary (times, elapsed, paused, active, exercises, rounds,
  status), session notes (edit), Exercise notes (edit), Timeline (since start, segment, exercise,
  actual of planned, ended by, paused; open segments of a running session show "running"), Delete.
  Entries without details say so. Menu: Export and Share, each with session summaries (the sessions
  CSV), step-by-step details (the details CSV) or both in one Excel file (the XLSX).
- **Settings**: speech, duck other audio, vibration mode, warning ticks, keep screen on, mute;
  Test buttons for each sound and for speech; Backup export / share / restore; version.

## Module ownership

| Module | Files |
|---|---|
| contracts (fixed) | `data/Models.kt`, `engine/SessionState.kt`, `engine/Cues.kt` |
| storage | `data/Json.kt`, `data/Triggers.kt`, `data/Repository.kt`, `io/Backup.kt` |
| engine | `engine/WorkoutEngine.kt`, `engine/Timeline.kt` |
| parsing | `io/CsvParser.kt`, `io/XlsxReader.kt`, `io/WorkoutTableParser.kt` |
| writing | `io/XlsxWriter.kt`, `io/Exporters.kt` |
| audio + service | `audio/Tones.kt`, `audio/Speaker.kt`, `audio/AudioCues.kt`, `service/WorkoutService.kt` |
| app + core UI | `ExertrackApp.kt`, `MainActivity.kt`, `ui/AppRoot.kt`, `ui/theme/Theme.kt`, `ui/Format.kt`, `ui/Common.kt`, `ui/HomeScreen.kt`, `ui/SettingsScreen.kt` |
| editor + import UI | `ui/EditorScreen.kt`, `ui/RowEditSheet.kt`, `ui/ImportScreen.kt` |
| active + log UI | `ui/ActiveWorkoutScreen.kt`, `ui/EndDialogs.kt`, `ui/LogScreen.kt`, `ui/SessionNotes.kt` |
