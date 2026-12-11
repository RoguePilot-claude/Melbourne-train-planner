package au.trainplanner.gtfs

import au.trainplanner.routing.Connection
import au.trainplanner.routing.Footpath
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.TripInfo
import java.time.LocalDate

data class TimetableBuild(
    val timetable: Timetable,
    /** Things the user may want to know, such as a walking link whose station was not found. */
    val warnings: List<String>,
)

/**
 * Turns GTFS rows into the router's [Timetable] for one service day.
 *
 * - Platforms are grouped into their parent station, so "Flinders Street" is one place.
 * - Trips from the previous service day that run past midnight are included, shifted back
 *   by 24 hours, so a 00:30 train after a late night is still found.
 * - Walks come from transfers.txt (transfer_type 2 between different stations) plus the
 *   [WalkingLink] list, matched by station name.
 */
object TimetableBuilder {
    private const val DAY = 86_400

    fun build(
        gtfs: InMemoryGtfs,
        date: LocalDate,
        links: List<WalkingLink> = WalkingLinks.DEFAULTS,
        defaultMinChangeSeconds: Int = Timetable.DEFAULT_MIN_CHANGE,
    ): TimetableBuild {
        val warnings = mutableListOf<String>()
        val stopsById = gtfs.stops.associateBy { it.id }

        // Map every stop to its station (the parent, or itself if it has none).
        fun stationIdOf(stopId: String): String = stopsById[stopId]?.parentStation ?: stopId

        val calendar = ServiceCalendar(gtfs.calendars, gtfs.calendarDates)
        val today = calendar.activeServices(date)
        val yesterday = calendar.activeServices(date.minusDays(1))

        val routesById = gtfs.routes.associateBy { it.id }
        val tripRows = gtfs.trips.filter { it.serviceId in today || it.serviceId in yesterday }
        val timesByTrip = gtfs.stopTimes.groupBy { it.tripId }

        val stationIndex = LinkedHashMap<String, Int>()
        val stations = mutableListOf<Station>()
        fun indexOf(stationId: String): Int = stationIndex.getOrPut(stationId) {
            val name = displayName(stopsById[stationId]?.name ?: stationId)
            stations.add(Station(stations.size, stationId, name))
            stations.size - 1
        }

        val trips = mutableListOf<TripInfo>()
        val connections = mutableListOf<Connection>()
        for (trip in tripRows) {
            val times = timesByTrip[trip.id]?.sortedBy { it.sequence } ?: continue
            for (offset in buildList {
                if (trip.serviceId in today) add(0)
                if (trip.serviceId in yesterday) add(-DAY)
            }) {
                val hops = times.zipWithNext().filter { (a, b) -> a.departure + offset >= 0 && b.arrival >= a.departure }
                if (hops.isEmpty()) continue
                val t = trips.size
                val route = routesById[trip.routeId]
                val line = route?.let { it.shortName.ifBlank { it.longName } }.orEmpty().ifBlank { trip.routeId }
                trips.add(TripInfo(t, if (offset == 0) trip.id else "${trip.id}@prev", line, trip.headsign))
                for ((a, b) in hops) {
                    connections.add(
                        Connection(
                            from = indexOf(stationIdOf(a.stopId)),
                            to = indexOf(stationIdOf(b.stopId)),
                            departure = a.departure + offset,
                            arrival = b.arrival + offset,
                            trip = t,
                        ),
                    )
                }
            }
        }

        // transfers.txt: a time at one station sets its change time; between stations it is a walk.
        val footpaths = mutableListOf<Footpath>()
        val minChange = HashMap<Int, Int>()
        for (tr in gtfs.transfers) {
            val a = indexOf(stationIdOf(tr.fromStop))
            val b = indexOf(stationIdOf(tr.toStop))
            val secs = tr.minSeconds ?: continue
            if (a == b) minChange.merge(a, secs, ::maxOf)
            else if (tr.type == 2) footpaths.add(Footpath(a, b, secs))
        }

        val byName = stations.groupBy { Timetable.normaliseName(it.name) }
        for (link in links) {
            val a = byName[Timetable.normaliseName(link.stationA)]?.firstOrNull()
            val b = byName[Timetable.normaliseName(link.stationB)]?.firstOrNull()
            if (a == null || b == null) {
                val missing = listOfNotNull(link.stationA.takeIf { a == null }, link.stationB.takeIf { b == null })
                warnings.add("Walking link ${link.stationA} to ${link.stationB} skipped: no station named ${missing.joinToString(" or ")}")
                continue
            }
            footpaths.add(Footpath(a.index, b.index, link.seconds))
        }

        val changeTimes = IntArray(stations.size) { minChange[it] ?: defaultMinChangeSeconds }
        val tt = Timetable(stations, trips, connections, footpaths, changeTimes)
        return TimetableBuild(tt, warnings)
    }

    /** "Flinders Street Railway Station (Melbourne City)" becomes "Flinders Street". */
    fun displayName(raw: String): String = raw
        .replace(Regex("""\s*\(.*?\)\s*$"""), "")
        .replace(Regex("""\s+(Railway\s+)?Station$""", RegexOption.IGNORE_CASE), "")
        .trim()
}
