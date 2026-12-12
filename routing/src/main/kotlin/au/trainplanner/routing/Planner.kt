package au.trainplanner.routing

/**
 * Where the user wants to change trains.
 *
 * - Change at one station: [alightAt] and [boardAt] are the same.
 * - Walking link, such as Town Hall to Flinders Street: they differ, and the walk time
 *   comes from the timetable's footpaths.
 * - [boardLine], if set, is the line the next train must be on, for example
 *   "change at Caulfield onto a Frankston train". Without it the planner takes whatever
 *   leaves first, which at Caulfield could just be the next tunnel train.
 */
data class Interchange(val alightAt: Int, val boardAt: Int, val boardLine: String? = null) {
    val isWalk: Boolean get() = alightAt != boardAt

    fun label(tt: Timetable): String = buildString {
        append("Change at ${tt.station(alightAt).name}")
        if (isWalk) append(", walk to ${tt.station(boardAt).name}")
        if (boardLine != null) append(", ${vehicleName(boardLine)}")
    }
}

fun List<Interchange>.label(tt: Timetable): String =
    mapIndexed { i, ic -> ic.label(tt).let { if (i == 0) it else it.replaceFirstChar(Char::lowercase) } }
        .joinToString(", then ")

/**
 * One row of the side-by-side comparison. A null journey means no service fits (only for a
 * route forced with [Planner.via]; the comparison leaves those out).
 */
data class RouteOption(
    val label: String,
    /** The changes this row makes, in order. Empty for a direct train. */
    val interchanges: List<Interchange>,
    val journey: Journey?,
    /** The quickest option: the top row of a comparison. */
    val fastest: Boolean = false,
)

/** How much later than the fastest trip a change option may arrive and still be shown. */
const val REASONABLE_EXTRA_MINUTES = 30

/** The label of a trip with no change of train. */
const val DIRECT = "Direct, no change"

class Planner(private val tt: Timetable) {
    private val router = ConnectionScanRouter(tt)

    /** Fastest trip, with the router free to change wherever it likes. */
    fun fastest(origin: Int, destination: Int, departAfter: Seconds): Journey? =
        router.earliestArrival(origin, destination, departAfter)

    fun via(origin: Int, destination: Int, departAfter: Seconds, interchange: Interchange): Journey? =
        via(origin, destination, departAfter, listOf(interchange))

    /**
     * Fastest trip that changes at each of [interchanges], in order, and wherever else it
     * needs to in between. Because waiting at a station is always allowed, chaining the
     * earliest arrival of each part gives the earliest arrival for the whole pinned route.
     */
    fun via(origin: Int, destination: Int, departAfter: Seconds, interchanges: List<Interchange>): Journey? {
        val legs = mutableListOf<Leg>()
        var from = origin
        var readyAt = departAfter
        var line: String? = null
        for (ic in interchanges) {
            val part = router.earliestArrival(from, ic.alightAt, readyAt, firstLine = line) ?: return null
            legs += part.legs
            if (ic.isWalk) {
                val secs = tt.walkSeconds(ic.alightAt, ic.boardAt) ?: return null
                legs += Leg.Walk(ic.alightAt, ic.boardAt, part.arrival, part.arrival + secs)
                readyAt = part.arrival + secs
            } else {
                readyAt = part.arrival + tt.minChangeSeconds[ic.alightAt]
            }
            from = ic.boardAt
            line = ic.boardLine
        }
        val last = router.earliestArrival(from, destination, readyAt, firstLine = line) ?: return null
        legs += last.legs
        return Journey(legs)
    }

    /**
     * Changes worth offering, in three kinds:
     *  1. a station where a train from the origin meets a train to the destination;
     *  2. a walking link between such stations (State Library to Melbourne Central, Town
     *     Hall to Flinders Street, Arden to North Melbourne);
     *  3. a station on the way where you can switch to another line that doesn't serve
     *     the origin, such as Caulfield onto a Frankston train into the City Loop. The rest
     *     of the trip is then left free, so it may include one more change.
     */
    fun suggestInterchanges(origin: Int, destination: Int): List<Interchange> {
        val fromOrigin = tt.stationsSharingATripWith(origin) - origin - destination
        val toDestination = tt.stationsSharingATripWith(destination) - destination
        val result = LinkedHashSet<Interchange>()
        for (s in fromOrigin) if (s in toDestination) result.add(Interchange(s, s))
        for (s in fromOrigin) {
            for (f in tt.footpathsFrom[s]) {
                if (f.to in toDestination) result.add(Interchange(s, f.to))
            }
        }
        val originLines = tt.linesWithoutChangingFrom(origin)
        for (s in fromOrigin) {
            // Replacement buses aren't a choice: they run instead of trains, and the router uses
            // them anyway where they are the only service.
            for (line in tt.linesAt(s) - originLines) {
                if (!Timetable.isReplacementBus(line)) result.add(Interchange(s, s, line))
            }
        }
        return result.toList()
    }

    /**
     * The comparison the app shows: one row per place to change that works, quickest first,
     * with the first row marked [RouteOption.fastest]. The overall fastest trip is always in
     * the list: as the row for the change it makes, or as a row of its own when no suggested
     * change matches it (a direct train, say). A change that finds no trip, or arrives more
     * than [maxExtraMinutes] after the fastest, is left out, and rows that turn out to be the
     * same trip are merged. Ties go to fewer changes, then the router's own fastest pick,
     * then less walking, then the label. The Rust planner does the same.
     */
    fun compare(
        origin: Int,
        destination: Int,
        departAfter: Seconds,
        interchanges: List<Interchange> = suggestInterchanges(origin, destination),
        maxExtraMinutes: Int = REASONABLE_EXTRA_MINUTES,
    ): List<RouteOption> {
        val best = fastest(origin, destination, departAfter)
        val limit = best?.let { it.arrival + maxExtraMinutes * 60 }
        val rows = interchanges.mapNotNull { ic ->
            val j = via(origin, destination, departAfter, ic) ?: return@mapNotNull null
            when {
                limit != null && j.arrival > limit -> null
                // Staying on board through the "change" station: it's really a direct train.
                j.changes == 0 -> RouteOption(DIRECT, emptyList(), j)
                else -> RouteOption(ic.label(tt), listOf(ic), j)
            }
        }.toMutableList()
        if (best != null && rows.none { it.journey?.legs == best.legs }) {
            val ics = best.interchanges.map { (alight, board) -> Interchange(alight, board) }
            rows += RouteOption(if (ics.isEmpty()) DIRECT else ics.label(tt), ics, best)
        }
        val seen = HashSet<List<Leg>>()
        return rows
            .sortedWith(
                compareBy<RouteOption> { it.journey!!.arrival }
                    .thenBy { it.journey!!.changes }
                    .thenBy { it.journey!!.legs != best?.legs }
                    .thenBy { it.journey!!.walkSeconds }
                    .thenBy { it.label },
            )
            .filter { seen.add(it.journey!!.legs) }
            .mapIndexed { i, r -> if (i == 0) r.copy(fastest = true) else r }
    }
}
