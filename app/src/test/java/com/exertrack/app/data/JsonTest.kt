package com.exertrack.app.data

import com.exertrack.app.engine.Phase
import com.exertrack.app.engine.SessionSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonTest {

    private fun workoutWithMedia(): Workout = Workout(
        id = "w1",
        name = "Legs",
        rounds = 2,
        leadInSec = 5,
        notes = "Warm up first.\nStretch after.",
        createdAt = 1_000L,
        updatedAt = 2_000L,
        lastUsedAt = 3_000L,
        rows = listOf(
            WorkoutRow(id = "r1", name = "Squats", durationSec = 40, notes = "Deep", media = RowMedia("abc.mp4", MediaKind.VIDEO)),
            WorkoutRow(id = "r2", name = "Plank", durationSec = null, notes = "", media = null),
            WorkoutRow.rest(15, notes = "Drink", id = "r4"),
            WorkoutRow(id = "r3", name = "Lunges", durationSec = 30, media = RowMedia("pending/def.jpg", MediaKind.IMAGE)),
            WorkoutRow.rest(null, id = "r5"),
        ),
    )

    @Test
    fun `workout with notes and media round-trips`() {
        val original = workoutWithMedia()
        val parsed = Json.parseWorkoutsFile(Json.workoutsDocument(listOf(original)))
        assertEquals(listOf(original), parsed.workouts)
        assertFalse(parsed.converted)
    }

    @Test
    fun `row json carries the media object`() {
        val o = Json.row(workoutWithMedia().rows[0])
        val media = o.getJSONObject("media")
        assertEquals("abc.mp4", media.getString("file"))
        assertEquals("VIDEO", media.getString("kind"))
        assertTrue(Json.row(workoutWithMedia().rows[1]).isNull("media"))
    }

    @Test
    fun `thumb file name and pending flag derive from the file name`() {
        val video = RowMedia("abc.mp4", MediaKind.VIDEO)
        assertEquals("abc.thumb.jpg", video.thumbFile)
        assertFalse(video.isPending)

        val pending = RowMedia("pending/def.jpg", MediaKind.IMAGE)
        assertEquals("pending/def.thumb.jpg", pending.thumbFile)
        assertTrue(pending.isPending)
    }

    @Test
    fun `unknown media kind parses to null media`() {
        val row = JSONObject()
            .put("id", "r9")
            .put("name", "Burpees")
            .put("media", JSONObject().put("file", "x.gif").put("kind", "ANIMATION"))
        assertNull(Json.row(row).media)
    }

    @Test
    fun `media without a file name parses to null media`() {
        val row = JSONObject()
            .put("name", "Burpees")
            .put("media", JSONObject().put("file", "").put("kind", "IMAGE"))
        assertNull(Json.row(row).media)
    }

    @Test
    fun `missing media and notes keys parse to defaults`() {
        val row = JSONObject().put("id", "r1").put("name", "Squats").put("durationSec", 40)
        val parsedRow = Json.row(row)
        assertNull(parsedRow.media)
        assertEquals("", parsedRow.notes)

        val explicitNull = JSONObject().put("name", "Plank").put("media", JSONObject.NULL)
        assertNull(Json.row(explicitNull).media)

        val workout = JSONObject()
            .put("id", "w1")
            .put("name", "Legs")
            .put("rows", org.json.JSONArray().put(row))
        val parsedWorkout = Json.workout(workout)
        assertEquals("", parsedWorkout.notes)
        assertEquals(1, parsedWorkout.rows.size)
        assertEquals(40, parsedWorkout.rows[0].durationSec)
    }

    @Test
    fun `older workouts document without notes or media still loads`() {
        val text = """
            {"schemaVersion":1,"workouts":[
              {"id":"w1","name":"Old","rows":[{"id":"r1","name":"Jog","durationSec":60,"triggerSec":null,"notes":"Easy"}],
               "rounds":1,"leadInSec":3,"createdAt":1,"updatedAt":2,"lastUsedAt":null,"sourceUri":null,"sourceSheet":null}
            ]}
        """.trimIndent()
        val workouts = Json.parseWorkoutsDocument(text)
        assertEquals(1, workouts.size)
        assertEquals("", workouts[0].notes)
        assertEquals("Easy", workouts[0].rows[0].notes)
        assertNull(workouts[0].rows[0].media)
    }

    @Test
    fun `triggers in an older document become rests, the last one only with several rounds`() {
        fun document(rounds: Int) = """
            {"schemaVersion":1,"orderVersion":1,"workouts":[
              {"id":"w1","name":"Old","rounds":$rounds,"leadInSec":3,"createdAt":1,"updatedAt":2,"rows":[
                {"id":"a","name":"Push-ups","durationSec":40,"triggerSec":15,"notes":"Slow","media":{"file":"p.jpg","kind":"IMAGE"}},
                {"id":"b","name":"Squats","durationSec":30,"triggerSec":1,"notes":"","media":null},
                {"id":"c","name":"Plank","durationSec":null,"triggerSec":null,"notes":"","media":null},
                {"id":"d","name":"Lunges","durationSec":45,"triggerSec":60,"notes":"","media":null}
              ]}
            ]}
        """.trimIndent()

        val once = Json.parseWorkoutsFile(document(rounds = 1))
        assertTrue(once.converted)
        assertTrue(once.complete)
        assertEquals(
            listOf(
                WorkoutRow(id = "a", name = "Push-ups", durationSec = 40, notes = "Slow", media = RowMedia("p.jpg", MediaKind.IMAGE)),
                WorkoutRow.rest(15, id = "?"),
                WorkoutRow(id = "b", name = "Squats", durationSec = 30), // 1 second meant "straight on"
                WorkoutRow(id = "c", name = "Plank"),
                WorkoutRow.rest(null, id = "?"), // blank meant "wait for a tap"
                WorkoutRow(id = "d", name = "Lunges", durationSec = 45),
            ),
            once.workouts.single().rows.map { if (it.isRest) it.copy(id = "?") else it },
        )
        val rests = once.workouts.single().rows.filter { it.isRest }
        assertEquals(2, rests.map { it.id }.filter { it.isNotEmpty() }.toSet().size)

        val twice = Json.parseWorkoutsDocument(document(rounds = 2)).single()
        assertEquals(60, twice.rows.last().durationSec)
        assertTrue(twice.rows.last().isRest)
        assertEquals(7, twice.rows.size)
    }

    @Test
    fun `a document with rests as rows ignores a stray trigger`() {
        val text = """
            {"schemaVersion":1,"orderVersion":1,"restRowsVersion":1,"workouts":[
              {"id":"w1","name":"New","rounds":2,"rows":[
                {"id":"a","name":"Push-ups","rest":false,"durationSec":40,"triggerSec":15},
                {"id":"r","name":"Rest","rest":true,"durationSec":null},
                {"id":"s","name":"rest","durationSec":20}
              ]}
            ]}
        """.trimIndent()
        assertEquals(
            listOf(WorkoutRow(id = "a", name = "Push-ups", durationSec = 40), WorkoutRow.rest(null, id = "r"), WorkoutRow.rest(20, id = "s")),
            Json.parseWorkoutsDocument(text).single().rows,
        )
    }

    @Test
    fun `a session snapshot round-trips, and one from before rests were rows cannot be resumed`() {
        val snapshot = SessionSnapshot(
            sessionId = "s1", workoutId = "w1", phase = Phase.REST, stepIndex = 3, remainingMs = 4_000, phaseElapsedMs = 11_000,
            completedSteps = listOf(0, 1, 2), startedAtWall = 1_000, pausedMs = 500, savedAtWall = 90_000,
        )
        val text = Json.snapshotDocument(snapshot)
        assertEquals(snapshot, Json.parseSnapshotDocument(text))
        assertTrue(snapshot.canResume)

        val older = JSONObject(text).apply { remove("restRowsVersion") }.toString()
        val read = Json.parseSnapshotDocument(older)
        assertFalse(read.canResume)
        // Enough is left to close the session in the log.
        assertEquals(snapshot.copy(phase = Phase.IDLE), read)

        val waiting = JSONObject(text).put("phase", "WAITING").toString() // a phase that no longer exists
        assertFalse(Json.parseSnapshotDocument(waiting).canResume)
    }
}
