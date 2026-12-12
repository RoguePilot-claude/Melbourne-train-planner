package au.trainplanner.gtfs

import au.trainplanner.routing.LatLon
import java.time.DayOfWeek
import java.time.LocalDate

data class GtfsStop(
    val id: String,
    val name: String,
    val lat: Double?,
    val lon: Double?,
    /** 0 = platform or stop, 1 = station, 2 = entrance, 3 = generic node, 4 = boarding area. */
    val locationType: Int,
    val parentStation: String?,
    /** The platform number shown to riders ("1", "2A"), from platform_code; null if none. */
    val platformCode: String? = null,
)

data class GtfsRoute(
    val id: String,
    val shortName: String,
    val longName: String,
    val type: Int,
    /** route_color, such as "34ACE1", or null. */
    val color: String? = null,
)

data class GtfsTrip(
    val id: String,
    val routeId: String,
    val serviceId: String,
    val headsign: String,
    val directionId: Int?,
)

data class GtfsStopTime(
    val tripId: String,
    val arrival: Int,
    val departure: Int,
    val stopId: String,
    val sequence: Int,
)

data class GtfsCalendar(
    val serviceId: String,
    /** Monday first, as in calendar.txt. */
    val days: BooleanArray,
    val start: LocalDate,
    val end: LocalDate,
) {
    fun runsOn(date: LocalDate): Boolean =
        !date.isBefore(start) && !date.isAfter(end) && days[date.dayOfWeek.value - DayOfWeek.MONDAY.value]

    override fun equals(other: Any?) = other is GtfsCalendar && other.serviceId == serviceId &&
        other.days.contentEquals(days) && other.start == start && other.end == end
    override fun hashCode() = serviceId.hashCode()
}

data class GtfsCalendarDate(val serviceId: String, val date: LocalDate, val added: Boolean)

/**
 * A transfers.txt row. [fromTrip] and [toTrip] are set on trip-to-trip rows; with
 * transfer_type 4 they mean "stay in your seat": the same train carries on as another trip,
 * as Metro Tunnel trains do at Town Hall (a Cranbourne trip becomes a Sunbury trip).
 */
data class GtfsTransfer(
    val fromStop: String,
    val toStop: String,
    val type: Int,
    val minSeconds: Int?,
    val fromTrip: String? = null,
    val toTrip: String? = null,
) {
    val isInSeat: Boolean get() = type == IN_SEAT && fromTrip != null && toTrip != null

    companion object {
        const val IN_SEAT = 4
    }
}

/**
 * Receives GTFS rows as they are read. The app's Room importer implements this so the
 * big stop_times file never has to sit in memory; tests use [InMemoryGtfs].
 */
interface GtfsSink {
    fun stop(s: GtfsStop) {}
    fun route(r: GtfsRoute) {}
    fun trip(t: GtfsTrip) {}
    fun stopTime(st: GtfsStopTime) {}
    fun calendar(c: GtfsCalendar) {}
    fun calendarDate(d: GtfsCalendarDate) {}
    fun transfer(t: GtfsTransfer) {}
    /** A track shape from shapes.txt, already simplified; near-duplicates are skipped. */
    fun shape(points: List<LatLon>) {}
    /** Called once after every file has been read. */
    fun finished() {}
}

class InMemoryGtfs : GtfsSink {
    val stops = mutableListOf<GtfsStop>()
    val routes = mutableListOf<GtfsRoute>()
    val trips = mutableListOf<GtfsTrip>()
    val stopTimes = mutableListOf<GtfsStopTime>()
    val calendars = mutableListOf<GtfsCalendar>()
    val calendarDates = mutableListOf<GtfsCalendarDate>()
    val transfers = mutableListOf<GtfsTransfer>()
    val shapes = mutableListOf<List<LatLon>>()

    override fun stop(s: GtfsStop) { stops += s }
    override fun route(r: GtfsRoute) { routes += r }
    override fun trip(t: GtfsTrip) { trips += t }
    override fun stopTime(st: GtfsStopTime) { stopTimes += st }
    override fun calendar(c: GtfsCalendar) { calendars += c }
    override fun calendarDate(d: GtfsCalendarDate) { calendarDates += d }
    override fun transfer(t: GtfsTransfer) { transfers += t }
    override fun shape(points: List<LatLon>) { shapes += points }
}

/** Which service_ids run on a given day, from calendar.txt plus calendar_dates.txt exceptions. */
class ServiceCalendar(
    private val calendars: List<GtfsCalendar>,
    private val exceptions: List<GtfsCalendarDate>,
) {
    fun activeServices(date: LocalDate): Set<String> {
        val active = calendars.filter { it.runsOn(date) }.mapTo(HashSet()) { it.serviceId }
        for (e in exceptions) {
            if (e.date != date) continue
            if (e.added) active.add(e.serviceId) else active.remove(e.serviceId)
        }
        return active
    }
}
