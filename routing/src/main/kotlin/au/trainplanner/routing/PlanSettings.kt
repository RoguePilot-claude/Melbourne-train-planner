package au.trainplanner.routing

/**
 * The Settings tab: how much slower a change option may be than the fastest, extra time to
 * change trains, walking pace and whether live info updates by itself. The Rust app has the
 * same choices (`settings.rs`).
 */
data class PlanSettings(
    val cutoffMinutes: Int = REASONABLE_EXTRA_MINUTES,
    val extraChangeMinutes: Int = 0,
    val walkPercent: Int = 100,
    /** Refresh live info every two minutes for an hour after planning. */
    val liveAuto: Boolean = true,
) {
    /** Whether planning needs a changed copy of the timetable. */
    val changesTimetable: Boolean get() = extraChangeMinutes != 0 || walkPercent != 100

    /** Keeps each value to one of its choices, falling back to the default. */
    fun checked(): PlanSettings {
        val d = PlanSettings()
        return copy(
            cutoffMinutes = cutoffMinutes.takeIf { it in CUTOFF_CHOICES } ?: d.cutoffMinutes,
            extraChangeMinutes = extraChangeMinutes.takeIf { it in EXTRA_CHANGE_CHOICES } ?: d.extraChangeMinutes,
            walkPercent = walkPercent.takeIf { it in WALK_CHOICES } ?: d.walkPercent,
        )
    }

    companion object {
        /** Change options shown: up to this many minutes slower than the fastest trip. */
        val CUTOFF_CHOICES = listOf(15, 30, 45, 60)
        /** Extra minutes added to every station's minimum change time. */
        val EXTRA_CHANGE_CHOICES = listOf(0, 2, 5)
        /** Walking pace as a percentage of the timetable's walking times. */
        val WALK_CHOICES = listOf(100, 125, 150)

        /** The next choice after [current], wrapping round: for a setting you tap to step. */
        fun nextChoice(choices: List<Int>, current: Int): Int {
            val i = choices.indexOf(current)
            return choices[if (i < 0) 0 else (i + 1) % choices.size]
        }
    }
}

/**
 * A copy of this timetable with the extra change time and walking pace applied, or this one
 * when the settings leave it as it is. Trips, stations and the order of connections stay the
 * same, so journeys planned on the copy can be shown with the original.
 */
fun Timetable.tuned(s: PlanSettings): Timetable {
    if (!s.changesTimetable) return this
    val extra = s.extraChangeMinutes * 60
    val walks = footpathsFrom.flatMap { list ->
        list.map { it.copy(seconds = ((it.seconds.toLong() * s.walkPercent + 99) / 100).toInt()) }
    }
    val change = IntArray(minChangeSeconds.size) { minChangeSeconds[it] + extra }
    return Timetable(stations, trips, connections, walks, change, lineColors).also {
        it.stopStation = stopStation
        it.routeLine = routeLine
    }
}
