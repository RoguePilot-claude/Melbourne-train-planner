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
    /** Position for the map; NaN when the feed has none. */
    val lat: Double = Double.NaN,
    val lon: Double = Double.NaN,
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
    /**
     * The line this hop runs as, when it differs from the trip's own: a train that carries
     * on as another line (Cranbourne becomes Sunbury at Town Hall) is one trip whose later
     * hops name the new line. Null means [TripInfo.lineName].
     */
    val line: String? = null,
    /** Platform numbers where this hop leaves and arrives, when the timetable gives them. */
    val fromPlatform: String? = null,
    val toPlatform: String? = null,
)

/** A trip, with the line name shown to the user (for example "Upfield" or "Pakenham"). */
data class TripInfo(
    val index: Int,
    val gtfsId: String,
    val lineName: String,
    val headsign: String,
    /**
     * For a train that carries on as another trip (see [Connection.line]): where each part
     * starts and its headsign, in order. Empty for an ordinary trip.
     */
    val parts: List<TripPart> = emptyList(),
)

/** One part of a train that carries on as another trip: from [startsAt] it shows [headsign]. */
data class TripPart(val startsAt: Seconds, val headsign: String)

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
    /** Map colour (ARGB) of each line name, from routes.txt route_color. */
    val lineColors: Map<String, Int> = emptyMap(),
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

    /**
     * Every GTFS stop id (platforms and stations) to the station it belongs to, and every
     * route id to the line name it is shown as. Filled in by the timetable builder; the live
     * feed names stops and routes by these ids.
     */
    var stopStation: Map<String, Int> = emptyMap()
    var routeLine: Map<String, String> = emptyMap()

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

    /** Where the train is going, for the part of it this ride boards. */
    fun headsignFor(ride: Leg.Ride): String {
        val trip = trips[ride.trip]
        return trip.parts.lastOrNull { it.startsAt <= ride.start }?.headsign ?: trip.headsign
    }

    /** The line a hop runs as. */
    fun lineOf(c: Connection): String = c.line ?: trips[c.trip].lineName

    /** Names of the lines whose trains leave [station]. */
    fun linesAt(station: Int): Set<String> {
        val result = HashSet<String>()
        for (c in connections) if (c.from == station) result.add(lineOf(c))
        return result
    }

    /**
     * Every line you can be on without changing trains after boarding at [station],
     * including lines a train turns into further along (Cranbourne carrying on as Sunbury).
     */
    fun linesWithoutChangingFrom(station: Int): Set<String> {
        val result = HashSet<String>()
        for (t in tripsServing(station)) for (ci in tripConnections[t]) result.add(lineOf(connections[ci]))
        return result
    }

    /**
     * The lines a ride is on, in order, each with the station where it starts. More than
     * one entry means the train carries on as another line partway, without a change.
     */
    fun rideSegments(ride: Leg.Ride): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        for (ci in tripConnections[ride.trip]) {
            val c = connections[ci]
            if (c.departure < ride.start || c.arrival > ride.end) continue
            val line = lineOf(c)
            if (out.lastOrNull()?.first != line) out.add(line to c.from)
        }
        return out.ifEmpty { listOf(trips[ride.trip].lineName to ride.from) }
    }

    /** The platforms a ride leaves from and arrives at, where the timetable gives them. */
    fun platforms(ride: Leg.Ride): Pair<String?, String?> {
        var from: String? = null
        var to: String? = null
        for (ci in tripConnections[ride.trip]) {
            val c = connections[ci]
            if (c.from == ride.from && c.departure == ride.start) from = c.fromPlatform
            if (c.to == ride.to && c.arrival == ride.end) to = c.toPlatform
        }
        return from to to
    }

    fun tripsServing(station: Int): Set<Int> {
        val result = HashSet<Int>()
        for (c in connections) if (c.from == station || c.to == station) result.add(c.trip)
        return result
    }

    companion object {
        const val DEFAULT_MIN_CHANGE: Seconds = 180

        /** Rail replacement buses are named "<line> replacement bus" by the gtfs module. */
        fun isReplacementBus(line: String): Boolean = line.endsWith("replacement bus", ignoreCase = true)

        fun normaliseName(name: String): String = name
            .lowercase()
            .replace(Regex("""\b(railway|train)?\s*station\b"""), "")
            .replace(Regex("""\(.*?\)"""), "")
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }
}
