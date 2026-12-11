package au.trainplanner.app.data.importer

import android.content.Context
import android.net.Uri
import au.trainplanner.app.data.db.AppDatabase
import au.trainplanner.app.data.db.CalendarDateEntity
import au.trainplanner.app.data.db.CalendarEntity
import au.trainplanner.app.data.db.FeedInfoEntity
import au.trainplanner.app.data.db.RouteEntity
import au.trainplanner.app.data.db.StopEntity
import au.trainplanner.app.data.db.StopTimeEntity
import au.trainplanner.app.data.db.TransferEntity
import au.trainplanner.app.data.db.TripEntity
import au.trainplanner.gtfs.GtfsCalendar
import au.trainplanner.gtfs.GtfsCalendarDate
import au.trainplanner.gtfs.GtfsReader
import au.trainplanner.gtfs.GtfsRoute
import au.trainplanner.gtfs.GtfsSink
import au.trainplanner.gtfs.GtfsStop
import au.trainplanner.gtfs.GtfsStopTime
import au.trainplanner.gtfs.GtfsTransfer
import au.trainplanner.gtfs.GtfsTrip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Loads the metro train timetable into Room, either straight from the Transport Victoria
 * download (streamed, never saved whole) or from a zip the user picks on the phone.
 */
class GtfsImporter(
    private val context: Context,
    private val db: AppDatabase,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(2, TimeUnit.MINUTES)
        .build(),
) {
    /** Progress callback gets the number of stop_times rows written so far. */
    suspend fun importFromUrl(url: String, onProgress: (Long) -> Unit = {}): Long = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Download failed: empty response")
            importStream(body.byteStream(), url, onProgress)
        }
    }

    suspend fun importFromUri(uri: Uri, onProgress: (Long) -> Unit = {}): Long = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")
        input.use { importStream(it, uri.lastPathSegment ?: "picked file", onProgress) }
    }

    private suspend fun importStream(input: InputStream, source: String, onProgress: (Long) -> Unit): Long {
        val ctx = coroutineContext
        val dao = db.gtfsDao()
        var count = 0L
        db.runInTransaction {
            dao.clearStops(); dao.clearRoutes(); dao.clearTrips(); dao.clearStopTimes()
            dao.clearCalendars(); dao.clearCalendarDates(); dao.clearTransfers()

            val sink = object : GtfsSink {
                val stops = Batch<StopEntity>(dao::insertStops)
                val routes = Batch<RouteEntity>(dao::insertRoutes)
                val trips = Batch<TripEntity>(dao::insertTrips)
                val stopTimes = Batch<StopTimeEntity>(dao::insertStopTimes)
                val calendars = Batch<CalendarEntity>(dao::insertCalendars)
                val dates = Batch<CalendarDateEntity>(dao::insertCalendarDates)
                val transfers = Batch<TransferEntity>(dao::insertTransfers)
                var firstDay: Long? = null
                var lastDay: Long? = null

                override fun stop(s: GtfsStop) =
                    stops.add(StopEntity(s.id, s.name, s.lat, s.lon, s.locationType, s.parentStation))
                override fun route(r: GtfsRoute) = routes.add(RouteEntity(r.id, r.shortName, r.longName, r.type))
                override fun trip(t: GtfsTrip) =
                    trips.add(TripEntity(t.id, t.routeId, t.serviceId, t.headsign, t.directionId))
                override fun stopTime(st: GtfsStopTime) {
                    stopTimes.add(StopTimeEntity(st.tripId, st.sequence, st.stopId, st.arrival, st.departure))
                    count++
                    if (count % 50_000 == 0L) {
                        ctx.ensureActive()
                        onProgress(count)
                    }
                }
                override fun calendar(c: GtfsCalendar) {
                    val mask = c.days.foldIndexed(0) { i, acc, on -> if (on) acc or (1 shl i) else acc }
                    calendars.add(CalendarEntity(c.serviceId, mask, c.start.toEpochDay(), c.end.toEpochDay()))
                    firstDay = minOf(firstDay ?: Long.MAX_VALUE, c.start.toEpochDay())
                    lastDay = maxOf(lastDay ?: Long.MIN_VALUE, c.end.toEpochDay())
                }
                override fun calendarDate(d: GtfsCalendarDate) =
                    dates.add(CalendarDateEntity(d.serviceId, d.date.toEpochDay(), d.added))
                override fun transfer(t: GtfsTransfer) =
                    transfers.add(TransferEntity(fromStop = t.fromStop, toStop = t.toStop, type = t.type, minSeconds = t.minSeconds, fromTrip = t.fromTrip, toTrip = t.toTrip))
                override fun finished() {
                    listOf(stops, routes, trips, stopTimes, calendars, dates, transfers).forEach { it.flush() }
                    dao.insertFeedInfo(
                        FeedInfoEntity(
                            importedAtMillis = System.currentTimeMillis(),
                            source = source,
                            stopTimeCount = count,
                            firstDayEpoch = firstDay,
                            lastDayEpoch = lastDay,
                        ),
                    )
                }
            }
            GtfsReader().read(input, sink)
        }
        if (count == 0L) throw IOException("No train times found. Is this the GTFS Schedule zip?")
        onProgress(count)
        return count
    }

    private class Batch<T>(private val write: (List<T>) -> Unit, private val size: Int = 5_000) {
        private val rows = ArrayList<T>(size)
        fun add(row: T) {
            rows.add(row)
            if (rows.size >= size) flush()
        }
        fun flush() {
            if (rows.isNotEmpty()) write(ArrayList(rows))
            rows.clear()
        }
    }
}
