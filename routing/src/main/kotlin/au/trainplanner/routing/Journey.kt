package au.trainplanner.routing

sealed interface Leg {
    val from: Int
    val to: Int
    val start: Seconds
    val end: Seconds

    data class Ride(
        override val from: Int,
        override val to: Int,
        override val start: Seconds,
        override val end: Seconds,
        val trip: Int,
        /** Number of stops travelled, counting the one you get off at. */
        val stops: Int,
    ) : Leg

    data class Walk(
        override val from: Int,
        override val to: Int,
        override val start: Seconds,
        override val end: Seconds,
    ) : Leg
}

data class Journey(val legs: List<Leg>) {
    init {
        require(legs.isNotEmpty()) { "A journey needs at least one leg" }
    }

    val departure: Seconds get() = legs.first().start
    val arrival: Seconds get() = legs.last().end
    val durationSeconds: Int get() = arrival - departure
    val rides: List<Leg.Ride> get() = legs.filterIsInstance<Leg.Ride>()
    val changes: Int get() = (rides.size - 1).coerceAtLeast(0)
    val walkSeconds: Int get() = legs.filterIsInstance<Leg.Walk>().sumOf { it.end - it.start }

    /** Time spent standing on platforms between legs (not counting the wait before the first train). */
    val waitSeconds: Int get() = legs.zipWithNext().sumOf { (a, b) -> (b.start - a.end).coerceAtLeast(0) }

    /** Stations where the user gets off one train and later boards another. */
    val interchanges: List<Pair<Int, Int>>
        get() = rides.zipWithNext().map { (a, b) -> a.to to b.from }
}

/** Formats seconds-after-midnight as a 24 hour clock time, wrapping past midnight. */
fun Seconds.toClock(): String {
    val total = ((this % 86_400) + 86_400) % 86_400
    return "%02d:%02d".format(total / 3600, (total % 3600) / 60)
}

fun Journey.describe(tt: Timetable): String = buildString {
    for (leg in legs) {
        when (leg) {
            is Leg.Ride -> {
                val segs = tt.rideSegments(leg)
                append("${leg.start.toClock()} ${vehicleName(segs.first().first)} ${tt.station(leg.from).name} -> ")
                append("${tt.station(leg.to).name} ${leg.end.toClock()} (${leg.stops} stop${if (leg.stops == 1) "" else "s"}")
                for ((line, at) in segs.drop(1)) append(", becomes $line at ${tt.station(at).name}")
                append(")\n")
            }
            is Leg.Walk -> append(
                "${leg.start.toClock()} walk ${tt.station(leg.from).name} -> ${tt.station(leg.to).name} " +
                    "(${(leg.end - leg.start) / 60} min)\n",
            )
        }
    }
    append("Arrive ${arrival.toClock()}, ${durationSeconds / 60} min, $changes change(s), ")
    append("${waitSeconds / 60} min waiting, ${walkSeconds / 60} min walking")
}

/** "Upfield" becomes "Upfield train"; a replacement bus keeps its own name. */
fun vehicleName(line: String): String =
    if (line.contains("bus", ignoreCase = true)) line else "$line train"

/** The replacement buses this journey uses, by name ("Upfield replacement bus"), in order. */
fun Journey.replacementBuses(tt: Timetable): List<String> =
    rides.flatMap { r -> tt.rideSegments(r).map { it.first } }.filter(Timetable::isReplacementBus).distinct()

/** True when this ride starts on a replacement bus rather than a train. */
fun Timetable.isBus(ride: Leg.Ride): Boolean = Timetable.isReplacementBus(rideSegments(ride).first().first)
