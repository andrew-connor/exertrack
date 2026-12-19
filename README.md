# Exertrack

A personal Android interval-workout timer. Build a workout as a table of exercises and rests (name,
duration, notes), run it with big glanceable controls and audible cues, and keep a log of every session.

## Features

- **Timer screen**: large countdown, current exercise and notes, an exercise counter
  (`5/10 · Round 2 of 3`), the full list of exercises and rests that follows along, and Back /
  Start-Pause / Skip controls.
- **Rests are rows of their own**: a workout is one list of exercises and rests, and each item rolls
  straight into the next. One without a duration runs until you tap: Done ends a rep-based exercise,
  Start next ends a rest.
- **Rounds**: repeat the whole list any number of times. A rest at the end of the list only runs
  between rounds.
- **Cues**: distinct chimes for "exercise done" and "go", 3-2-1 warning ticks, a "get ready" countdown
  before the first exercise, optional spoken announcements of the next exercise, and vibration when the
  phone is silenced. Chimes duck other audio rather than pausing it.
- **Runs in the background**: a foreground service keeps the timer and chimes going with the screen
  off or another app in front, with Pause / Skip / End actions in the notification.
- **Edits anywhere**: change an exercise from the timer screen or the table editor; edits persist and
  a running countdown adjusts immediately.
- **Delete several workouts at once**: tap Select on the home screen, pick them one by one, as a whole
  stretch (tap the first, press and hold the last) or all together, and delete. Their log entries stay.
- **Import**: read `.xlsx` or `.csv` files from the phone. Every sheet in a workbook becomes a workout
  (or replaces an existing one) in a single import, with a preview that flags rows it could not read.
  Header rows are detected automatically.
- **Log**: start and finish times, elapsed time, completed exercises, status, notes and a full timeline
  for every session, with CSV and formatted XLSX export and a share sheet.
- **Backup**: export and restore all workouts, photos and videos, log entries and settings as one zip file.

## Spreadsheet layout

Three columns, with or without a header row:

| Exercise | Duration (s) | Notes |
|---|---|---|
| Jumping jacks | 40 | Warm-up pace |
| Rest | 15 | |
| Push-ups | | 10 reps |
| Rest | | |
| Plank | 1:30 | Keep hips level |

- A row named `Rest` is a rest, anything else is an exercise. Rows run in order, each one straight into
  the next, so there is a rest only where there is a row for it.
- Duration: seconds, or `m:ss`. Blank means it runs until you tap (Done for an exercise, Start next for
  a rest).
- Notes are shown while the exercise is coming up or running; those of a rest while it runs.

Older sheets with a trigger column (exercise, duration, trigger, notes) still import. A trigger of N
seconds becomes a rest of N seconds after the exercise and a blank one a rest until you tap, while a
trigger of 1 second, once the way to say "go straight on", leaves no rest.

## Building

Open the project in Android Studio, let Gradle sync, connect a phone with USB debugging enabled and
press Run. The project keeps build output in `D:/gradle-builds/exertrack/` because the source tree lives
in a cloud-synced folder; adjust or remove that block in `build.gradle.kts` on another machine.

Command line (Windows, using the JDK bundled with Android Studio):

```
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat assembleDebug
.\gradlew.bat testDebugUnitTest
```

## Stack

Kotlin, Jetpack Compose (Material 3), kotlinx-coroutines. No third-party runtime libraries: JSON
storage uses the platform `org.json`, and the `.xlsx` reader and writer are small in-house
implementations over `java.util.zip` and `javax.xml`. Design notes are in `docs/DESIGN.md`.
