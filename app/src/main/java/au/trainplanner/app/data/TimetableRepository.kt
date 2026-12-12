package au.trainplanner.app.data

import android.content.Context
import android.os.SystemClock
import android.util.Log
import au.trainplanner.app.data.db.AppDatabase
import au.trainplanner.app.data.db.FeedInfoEntity
import au.trainplanner.gtfs.GtfsCalendar
import au.trainplanner.gtfs.GtfsCalendarDate
import au.trainplanner.gtfs.GtfsRoute
import au.trainplanner.gtfs.GtfsStop
import au.trainplanner.gtfs.GtfsStopTime
import au.trainplanner.gtfs.GtfsTransfer
import au.trainplanner.gtfs.GtfsTrip
import au.trainplanner.gtfs.InMemoryGtfs
import au.trainplanner.gtfs.ServiceCalendar
import au.trainplanner.gtfs.TimetableBuild
import au.trainplanner.gtfs.TimetableBuilder
import au.trainplanner.gtfs.WalkingLink
import au.trainplanner.gtfs.WalkingLinks
import au.trainplanner.routing.LatLon
import au.trainplanner.routing.TrackShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Builds the router's in-memory timetable for one day from Room. A weekday of metro trains
 * is tens of thousands of connections, which fits comfortably in memory, so the router
 * itself never touches the database.
 */
class TimetableRepository(
    private val context: Context,
    private val db: AppDatabase,
) {
    private val mutex = Mutex()
    /** The last two days built, so flipping between Today and Tomorrow doesn't rebuild. */
    private val cached = LinkedHashMap<LocalDate, TimetableBuild>()

    suspend fun feedInfo(): FeedInfoEntity? = withContext(Dispatchers.IO) { db.gtfsDao().feedInfo() }

    @Volatile private var shapes: TrackShapes? = null

    fun invalidate() {
        cached.clear()
        shapes = null
    }

    /** The track shapes for the map, read once (about 35,000 points). */
    suspend fun trackShapes(): TrackShapes = shapes ?: withContext(Dispatchers.IO) {
        val points = db.gtfsDao().allShapePoints()
        val list = ArrayList<List<LatLon>>()
        var current = -1
        for (p in points) {
            if (p.shape != current) {
                list.add(ArrayList())
                current = p.shape
            }
            (list.last() as ArrayList<LatLon>).add(LatLon(p.lat, p.lon))
        }
        TrackShapes(list).also { shapes = it }
    }

    suspend fun timetableFor(date: LocalDate): TimetableBuild = mutex.withLock {
        cached[date]?.let { return it }
        val started = SystemClock.elapsedRealtime()
        val build = withContext(Dispatchers.IO) { load(date) }
        Log.i("TimetableRepository", "Loaded $date in ${SystemClock.elapsedRealtime() - started} ms")
        cached[date] = build
        while (cached.size > 2) cached.remove(cached.keys.first())
        build
    }

    private fun load(date: LocalDate): TimetableBuild {
        val dao = db.gtfsDao()
        val calendars = dao.allCalendars().map { c ->
            GtfsCalendar(
                serviceId = c.serviceId,
                days = BooleanArray(7) { c.dayMask and (1 shl it) != 0 },
                start = LocalDate.ofEpochDay(c.startEpochDay),
                end = LocalDate.ofEpochDay(c.endEpochDay),
            )
        }
        val dates = dao.allCalendarDates().map { GtfsCalendarDate(it.serviceId, LocalDate.ofEpochDay(it.epochDay), it.added) }
        val services = ServiceCalendar(calendars, dates).let {
            it.activeServices(date) + it.activeServices(date.minusDays(1))
        }

        val gtfs = InMemoryGtfs()
        dao.allStops().forEach { gtfs.stop(GtfsStop(it.id, it.name, it.lat, it.lon, it.locationType, it.parentStation, it.platformCode)) }
        dao.allRoutes().forEach { gtfs.route(GtfsRoute(it.id, it.shortName, it.longName, it.type, it.color)) }
        calendars.forEach(gtfs::calendar)
        dates.forEach(gtfs::calendarDate)
        dao.allTransfers().forEach { gtfs.transfer(GtfsTransfer(it.fromStop, it.toStop, it.type, it.minSeconds, it.fromTrip, it.toTrip)) }

        val trips = services.toList().chunked(500).flatMap { dao.tripsForServices(it) }
        trips.forEach { gtfs.trip(GtfsTrip(it.id, it.routeId, it.serviceId, it.headsign, it.directionId)) }
        trips.map { it.id }.chunked(500).forEach { chunk ->
            dao.stopTimesForTrips(chunk).forEach {
                gtfs.stopTime(GtfsStopTime(it.tripId, it.arrival, it.departure, it.stopId, it.sequence))
            }
        }
        return TimetableBuilder.build(gtfs, date, walkingLinks())
    }

    /** Reads assets/walking_links.txt, falling back to the built-in list. */
    private fun walkingLinks(): List<WalkingLink> = runCatching {
        context.assets.open("walking_links.txt").bufferedReader().use { WalkingLinks.parse(it.readText()) }
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: WalkingLinks.DEFAULTS
}
