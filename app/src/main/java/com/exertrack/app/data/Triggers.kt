package com.exertrack.app.data

/**
 * Turns the older way of writing a workout into rows. A rest used to be no row of its own but the
 * "trigger" of the exercise before it: a number of seconds, or blank to wait for a tap. Workouts
 * and backups saved by earlier versions and spreadsheets with a trigger column still read that way.
 */
object Triggers {
    /**
     * A trigger of 1 second was the only way to say "go straight on", because blank and 0 meant
     * "wait for a tap". Rows follow each other directly now, so it leaves no rest behind.
     */
    const val STRAIGHT_ON_SEC = 1

    /** The rest [triggerSec] stands for, or null when the next exercise simply follows. */
    fun restFor(triggerSec: Int?): WorkoutRow? = when {
        triggerSec == null || triggerSec <= 0 -> WorkoutRow.rest(durationSec = null)
        triggerSec <= STRAIGHT_ON_SEC -> null
        else -> WorkoutRow.rest(triggerSec)
    }

    /**
     * [exercises], each with the rest its trigger stands for, as one list of rows. The last
     * trigger was only ever used between rounds, so it leaves a rest only when [rounds] > 1.
     */
    fun toRows(exercises: List<Pair<WorkoutRow, WorkoutRow?>>, rounds: Int): List<WorkoutRow> =
        exercises.flatMapIndexed { index, (row, rest) ->
            listOfNotNull(row, rest.takeIf { index < exercises.lastIndex || rounds > 1 })
        }
}
