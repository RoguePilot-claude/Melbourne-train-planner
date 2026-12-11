package au.trainplanner.routing

/**
 * Times are seconds after midnight of the service day. GTFS allows values past 24:00:00
 * for trips that run after midnight, so values above 86_400 are normal.
 */
typealias Seconds = Int

/** A station that people think of as one place (all platforms grouped under the GTFS parent). */
data class Station(
    val index: Int,
    val gtfsId: String,
    val name: String,
)

/**
 * One train hop between two consecutive stops of a trip. The Connection Scan Algorithm
 * walks a single array of these, sorted by departure time.
 */
data class Connection(
    val from: Int,
    val to: Int,
    val departure: Seconds,
    val arrival: Seconds,
    val trip: Int,
)

/** A trip, with the line name shown to the user (for example "Upfield" or "Pakenham"). */
data class TripInfo(
    val index: Int,
    val gtfsId: String,
    val lineName: String,
    val headsign: String,
)

/**
 * A walk between two different stations, such as Flinders Street to Town Hall.
 * The walk time includes getting from platform to platform.
 */
data class Footpath(
    val from: Int,
    val to: Int,
    val seconds: Seconds,
)

/**
 * Everything the router needs for one service day. Built by the gtfs module from the
 * timetable data, or by hand in tests.
 */
class Timetable(
    val stations: List<Station>,
    val trips: List<TripInfo>,
    connections: List<Connection>,
    footpaths: List<Footpath>,
    /** Minimum time to change between two trains at the same station, per station. */
    val minChangeSeconds: IntArray = IntArray(stations.size) { DEFAULT_MIN_CHANGE },
) {
    val connections: List<Connection> = connections.sortedWith(
        compareBy<Connection> { it.departure }.thenBy { it.arrival },
    )

    /** Footpaths grouped by origin station. Walks are made symmetric if only one way was given. */
    val footpathsFrom: Array<List<Footpath>>

    /** For each trip, the indexes into [connections] in travel order. */
    val tripConnections: Array<IntArray>

    private val byName: Map<String, Station> = stations.associateBy { normaliseName(it.name) }

    init {
        require(minChangeSeconds.size == stations.size) { "minChangeSeconds must have one entry per station" }
        val paths = HashMap<Pair<Int, Int>, Int>()
        for (f in footpaths) {
            if (f.from == f.to) continue
            paths.merge(f.from to f.to, f.seconds, ::minOf)
            paths.putIfAbsent(f.to to f.from, f.seconds)
        }
        val grouped = Array(stations.size) { mutableListOf<Footpath>() }
        for ((key, secs) in paths) grouped[key.first].add(Footpath(key.first, key.second, secs))
        footpathsFrom = Array(stations.size) { grouped[it].toList() }

        val perTrip = Array(trips.size) { mutableListOf<Int>() }
        this.connections.forEachIndexed { i, c -> perTrip[c.trip].add(i) }
        tripConnections = Array(trips.size) { t ->
            perTrip[t].sortedBy { this.connections[it].departure }.toIntArray()
        }
    }

    fun station(index: Int): Station = stations[index]

    /** Finds a station by name, ignoring case and words like "Station". */
    fun stationByName(name: String): Station? = byName[normaliseName(name)]

    fun walkSeconds(from: Int, to: Int): Int? = footpathsFrom[from].firstOrNull { it.to == to }?.seconds

    /** Stations served by at least one trip that also serves [station]. */
    fun stationsSharingATripWith(station: Int): Set<Int> {
        val result = HashSet<Int>()
        for (t in tripsServing(station)) {
            for (ci in tripConnections[t]) {
                result.add(connections[ci].from)
                result.add(connections[ci].to)
            }
        }
        return result
    }

    /** Names of the lines whose trains leave [station]. */
    fun linesAt(station: Int): Set<String> {
        val result = HashSet<String>()
        for (c in connections) if (c.from == station) result.add(trips[c.trip].lineName)
        return result
    }

    fun tripsServing(station: Int): Set<Int> {
        val result = HashSet<Int>()
        for (c in connections) if (c.from == station || c.to == station) result.add(c.trip)
        return result
    }

    companion object {
        const val DEFAULT_MIN_CHANGE: Seconds = 180

        fun normaliseName(name: String): String = name
            .lowercase()
            .replace(Regex("""\b(railway|train)?\s*station\b"""), "")
            .replace(Regex("""\(.*?\)"""), "")
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }
}
