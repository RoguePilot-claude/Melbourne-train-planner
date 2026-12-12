package au.trainplanner.app.data.importer

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import au.trainplanner.app.data.db.AppDatabase
import au.trainplanner.app.data.db.CalendarDateEntity
import au.trainplanner.app.data.db.CalendarEntity
import au.trainplanner.app.data.db.FeedInfoEntity
import au.trainplanner.app.data.db.RouteEntity
import au.trainplanner.app.data.db.ShapePointEntity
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
import au.trainplanner.routing.LatLon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** How far an import has got: bytes read of the zip (total is -1 if unknown) and train times saved. */
data class ImportProgress(val bytes: Long, val totalBytes: Long, val stopTimes: Long, val saving: Boolean)

/**
 * Loads the metro train timetable into Room, either from the Transport Victoria download or
 * from a zip the user picks on the phone.
 *
 * The download is never saved whole: the metro train zip (about 26 MB) is copied out of the
 * 260 MB stream at network speed and the connection closed, and only then is it written to the
 * database. Reading the network only as fast as Room can insert made the server reset the
 * stream ("stream was reset: PROTOCOL_ERROR") part way through.
 */
class GtfsImporter(
    private val context: Context,
    private val db: AppDatabase,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(2, TimeUnit.MINUTES)
        .build(),
) {
    suspend fun importFromUrl(url: String, onProgress: (ImportProgress) -> Unit = {}): Long = withContext(Dispatchers.IO) {
        val metro = File(context.cacheDir, "metro-gtfs.zip")
        try {
            val t = SystemClock.elapsedRealtime()
            download(url, metro, onProgress)
            Log.i(TAG, "Downloaded the metro zip (${metro.length() / 1_000_000} MB) in ${SystemClock.elapsedRealtime() - t} ms")
            metro.inputStream().buffered().use { importStream(it, metro.length(), url, onProgress) }
        } finally {
            metro.delete()
        }
    }

    private suspend fun download(url: String, metro: File, onProgress: (ImportProgress) -> Unit) {
        val ctx = coroutineContext
        val request = Request.Builder().url(url).build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
                val body = response.body ?: throw IOException("Download failed: empty response")
                val total = body.contentLength()
                val input = Counting(body.byteStream()) { bytes ->
                    ctx.ensureActive()
                    onProgress(ImportProgress(bytes, total, 0, saving = false))
                }
                val found = metro.outputStream().buffered().use { out -> GtfsReader().extractFeedZip(input, out) }
                if (!found) throw IOException("The download has no metro train timetable (folder 2). Has the file changed?")
            }
        } catch (e: IOException) {
            if (e.message?.startsWith("Download failed") == true || e.message?.startsWith("The download") == true) throw e
            throw IOException("Download failed (${e.message ?: e.javaClass.simpleName}). Check the connection and try again.", e)
        }
    }

    suspend fun importFromUri(uri: Uri, onProgress: (ImportProgress) -> Unit = {}): Long = withContext(Dispatchers.IO) {
        val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")
        input.use { importStream(it, size, uri.lastPathSegment ?: "picked file", onProgress) }
    }

    private suspend fun importStream(
        raw: InputStream,
        totalBytes: Long,
        source: String,
        onProgress: (ImportProgress) -> Unit,
    ): Long {
        val ctx = coroutineContext
        val dao = db.gtfsDao()
        var count = 0L
        val input = Counting(raw) { bytes -> onProgress(ImportProgress(bytes, totalBytes, count, saving = true)) }
        val started = SystemClock.elapsedRealtime()
        db.runInTransaction {
            Batch.writeMillis = 0
            dao.clearStops(); dao.clearRoutes(); dao.clearTrips(); dao.clearStopTimes()
            dao.clearCalendars(); dao.clearCalendarDates(); dao.clearTransfers(); dao.clearShapePoints()

            val sink = object : GtfsSink {
                val stops = Batch<StopEntity>(dao::insertStops)
                val routes = Batch<RouteEntity>(dao::insertRoutes)
                val trips = Batch<TripEntity>(dao::insertTrips)
                val stopTimes = Batch<StopTimeEntity>(dao::insertStopTimes)
                val calendars = Batch<CalendarEntity>(dao::insertCalendars)
                val dates = Batch<CalendarDateEntity>(dao::insertCalendarDates)
                val transfers = Batch<TransferEntity>(dao::insertTransfers)
                val shapePoints = Batch<ShapePointEntity>(dao::insertShapePoints)
                var shapeCount = 0
                var firstDay: Long? = null
                var lastDay: Long? = null

                override fun stop(s: GtfsStop) =
                    stops.add(StopEntity(s.id, s.name, s.lat, s.lon, s.locationType, s.parentStation, s.platformCode))
                override fun route(r: GtfsRoute) = routes.add(RouteEntity(r.id, r.shortName, r.longName, r.type, r.color))
                override fun shape(points: List<LatLon>) {
                    points.forEachIndexed { i, p -> shapePoints.add(ShapePointEntity(shapeCount, i, p.lat, p.lon)) }
                    shapeCount++
                }
                override fun trip(t: GtfsTrip) =
                    trips.add(TripEntity(t.id, t.routeId, t.serviceId, t.headsign, t.directionId))
                override fun stopTime(st: GtfsStopTime) {
                    stopTimes.add(StopTimeEntity(st.tripId, st.sequence, st.stopId, st.arrival, st.departure))
                    count++
                    if (count % 50_000 == 0L) ctx.ensureActive()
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
                    listOf(stops, routes, trips, stopTimes, calendars, dates, transfers, shapePoints).forEach { it.flush() }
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
        val total = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "Imported $count stop times in ${total} ms (${Batch.writeMillis} ms writing to the database)")
        if (count == 0L) throw IOException("No train times found. Is this the GTFS Schedule zip?")
        onProgress(ImportProgress(input.bytes, totalBytes, count, saving = true))
        return count
    }

    /** Counts bytes read and reports every 2 MB, so a long download shows how far it has got. */
    private class Counting(input: InputStream, private val report: (Long) -> Unit) : FilterInputStream(input) {
        var bytes = 0L
            private set
        private var nextReport = STEP

        override fun read(): Int = super.read().also { if (it >= 0) advance(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it.toLong()) }
        override fun skip(n: Long): Long = super.skip(n).also { advance(it) }

        private fun advance(n: Long) {
            bytes += n
            if (bytes >= nextReport) {
                nextReport = bytes + STEP
                report(bytes)
            }
        }

        private companion object {
            const val STEP = 2L * 1024 * 1024
        }
    }

    private class Batch<T>(private val write: (List<T>) -> Unit, private val size: Int = 5_000) {
        private val rows = ArrayList<T>(size)
        fun add(row: T) {
            rows.add(row)
            if (rows.size >= size) flush()
        }
        fun flush() {
            if (rows.isNotEmpty()) {
                val t = SystemClock.elapsedRealtime()
                write(rows)
                writeMillis += SystemClock.elapsedRealtime() - t
            }
            rows.clear()
        }

        companion object {
            /** Time spent inside Room inserts during the current import, for the log. */
            @Volatile var writeMillis = 0L
        }
    }

    private companion object {
        const val TAG = "GtfsImporter"
    }
}
