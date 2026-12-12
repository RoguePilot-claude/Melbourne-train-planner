package au.trainplanner.gtfs

import au.trainplanner.routing.Connection
import au.trainplanner.routing.Footpath
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.TripInfo
import au.trainplanner.routing.TripPart
import au.trainplanner.routing.parseGtfsColor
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
 * - Trips joined by in-seat transfers (transfer_type 4 with trip ids, as at Town Hall for
 *   Metro Tunnel trains) become one router trip, so staying on board is not a change.
 * - Walks come from transfers.txt (transfer_type 2 between different stations) plus the
 *   [WalkingLink] list, matched by station name.
 */
object TimetableBuilder {
    private const val DAY = 86_400
    private val PLATFORM_IN_NAME = Regex("""\bPlatform\s+(\w+)""", RegexOption.IGNORE_CASE)

    /** The platform number riders see: platform_code if given, else "Platform N" in the stop's name. */
    fun platformFromName(name: String, platformCode: String?): String? =
        platformCode?.trim()?.takeIf { it.isNotEmpty() } ?: PLATFORM_IN_NAME.find(name)?.groupValues?.get(1)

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

        // The platform a stop is: platform_code, or "Platform 2" in its name. Shared strings,
        // as there are only a few dozen distinct values.
        val platformNames = HashMap<String, String>()
        val platformOf = HashMap<String, String?>()
        fun platformOf(stopId: String): String? = platformOf.getOrPut(stopId) {
            val st = stopsById[stopId] ?: return@getOrPut null
            val code = platformFromName(st.name, st.platformCode)
            code?.let { platformNames.getOrPut(it) { it } }
        }

        val calendar = ServiceCalendar(gtfs.calendars, gtfs.calendarDates)
        val today = calendar.activeServices(date)
        val yesterday = calendar.activeServices(date.minusDays(1))

        val routesById = gtfs.routes.associateBy { it.id }
        val tripRows = gtfs.trips.filter { it.serviceId in today || it.serviceId in yesterday }
        val timesByTrip = gtfs.stopTimes.groupBy { it.tripId }

        // A station's position: its own, or the middle of its platforms if it has none.
        val platformSpots = HashMap<String, MutableList<GtfsStop>>()
        for (s in gtfs.stops) if (s.parentStation != null && s.lat != null && s.lon != null) {
            platformSpots.getOrPut(s.parentStation) { mutableListOf() }.add(s)
        }
        fun positionOf(stationId: String): Pair<Double, Double> {
            val own = stopsById[stationId]
            if (own?.lat != null && own.lon != null) return own.lat to own.lon
            val platforms = platformSpots[stationId] ?: return Double.NaN to Double.NaN
            return platforms.map { it.lat!! }.average() to platforms.map { it.lon!! }.average()
        }

        val stationIndex = LinkedHashMap<String, Int>()
        val stations = mutableListOf<Station>()
        fun indexOf(stationId: String): Int = stationIndex.getOrPut(stationId) {
            val name = displayName(stopsById[stationId]?.name ?: stationId)
            val (lat, lon) = positionOf(stationId)
            stations.add(Station(stations.size, stationId, name, lat, lon))
            stations.size - 1
        }

        // In-seat transfers (transfer_type 4): the same train carries on as the next trip.
        // Each chain is built as one router trip, so staying on board is never a "change".
        val continuesAs = HashMap<String, String>()
        val continuesFrom = HashSet<String>()
        for (tr in gtfs.transfers) {
            if (!tr.isInSeat) continue
            continuesAs.putIfAbsent(tr.fromTrip!!, tr.toTrip!!)
        }
        val tripById = tripRows.associateBy { it.id }

        val trips = mutableListOf<TripInfo>()
        val connections = mutableListOf<Connection>()
        for (offset in listOf(0, -DAY)) {
            val services = if (offset == 0) today else yesterday
            fun active(id: String?): GtfsTrip? = id?.let { tripById[it] }?.takeIf { it.serviceId in services }
            continuesFrom.clear()
            for ((from, to) in continuesAs) if (active(from) != null && active(to) != null) continuesFrom.add(to)
            for (head in tripRows) {
                if (head.serviceId !in services || head.id in continuesFrom) continue
                // Follow the chain head -> next -> ... while each part runs on this day.
                val chain = mutableListOf(head)
                while (chain.size < MAX_CHAIN) {
                    val next = active(continuesAs[chain.last().id]) ?: break
                    if (next in chain) break
                    chain.add(next)
                }
                val hops = mutableListOf<Pair<Pair<GtfsStopTime, GtfsStopTime>, String>>()
                val parts = mutableListOf<TripPart>()
                var prevLast: GtfsStopTime? = null
                for (part in chain) {
                    val times = timesByTrip[part.id]?.sortedBy { it.sequence } ?: continue
                    val line = lineName(routesById[part.routeId], part.routeId)
                    val first = times.first()
                    parts.add(TripPart(first.departure + offset, part.headsign))
                    // Joining hop when one part ends at a different station from where the next begins.
                    if (prevLast != null && stationIdOf(prevLast.stopId) != stationIdOf(first.stopId)) {
                        hops.add((prevLast to first) to line)
                    }
                    for (pair in times.zipWithNext()) hops.add(pair to line)
                    prevLast = times.last()
                }
                val valid = hops.filter { (h, _) -> h.first.departure + offset >= 0 && h.second.arrival >= h.first.departure }
                if (valid.isEmpty()) continue
                val t = trips.size
                val headLine = lineName(routesById[head.routeId], head.routeId)
                val id = chain.joinToString("+") { it.id }
                trips.add(
                    TripInfo(t, if (offset == 0) id else "$id@prev", headLine, head.headsign, parts.takeIf { it.size > 1 }.orEmpty()),
                )
                for ((h, line) in valid) {
                    val (a, b) = h
                    connections.add(
                        Connection(
                            from = indexOf(stationIdOf(a.stopId)),
                            to = indexOf(stationIdOf(b.stopId)),
                            departure = a.departure + offset,
                            arrival = b.arrival + offset,
                            trip = t,
                            line = line.takeIf { it != headLine },
                            fromPlatform = platformOf(a.stopId),
                            toPlatform = platformOf(b.stopId),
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
        val lineColors = HashMap<String, Int>()
        for (r in gtfs.routes) parseGtfsColor(r.color)?.let { lineColors.putIfAbsent(lineName(r, r.id), it) }
        val tt = Timetable(stations, trips, connections, footpaths, changeTimes, lineColors)
        tt.stopStation = buildMap { for (st in gtfs.stops) stationIndex[stationIdOf(st.id)]?.let { put(st.id, it) } }
        tt.routeLine = gtfs.routes.associate { it.id to lineName(it, it.id) }
        return TimetableBuild(tt, warnings)
    }

    private const val MAX_CHAIN = 8

    /**
     * The name shown for a route: "Upfield". Rail replacement buses in the Victorian feed are
     * all called "Replacement Bus", so they become "Upfield replacement bus".
     */
    fun lineName(route: GtfsRoute?, fallback: String): String {
        if (route == null) return fallback
        val short = route.shortName.trim()
        val long = route.longName.trim().removeSuffix(" Line").trim()
        return when {
            short.equals("Replacement Bus", ignoreCase = true) && long.isNotEmpty() -> "$long replacement bus"
            short.isNotEmpty() -> short
            long.isNotEmpty() -> long
            else -> fallback
        }
    }

    /** "Flinders Street Railway Station (Melbourne City)" becomes "Flinders Street". */
    fun displayName(raw: String): String = raw
        .replace(Regex("""\s*\(.*?\)\s*$"""), "")
        .replace(Regex("""\s+(Railway\s+)?Station$""", RegexOption.IGNORE_CASE), "")
        .trim()
}
