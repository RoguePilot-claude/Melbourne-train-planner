package au.trainplanner.gtfs

import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream

/**
 * Reads GTFS from a zip stream and passes rows to a [GtfsSink].
 *
 * Two layouts are accepted:
 *  - the full Transport Victoria "GTFS Schedule" zip, where each mode sits in a numbered
 *    folder holding its own zip (folder "2" is metropolitan train), or
 *  - a plain GTFS zip with stops.txt, trips.txt and so on at the top level.
 *
 * The stream is read once from start to finish, so it can come straight from a download
 * without saving the 260 MB outer zip to disk.
 */
class GtfsReader(
    /** Folder in the Victorian zip to read. "2" = metropolitan train, "1" = regional train. */
    private val feedFolder: String = METRO_TRAIN_FOLDER,
) {
    fun read(input: InputStream, sink: GtfsSink) {
        readZip(ZipInputStream(input), sink, nested = false)
        sink.finished()
    }

    /**
     * Copies this reader's feed (for example "2/google_transit.zip") out of a full Victorian zip
     * stream into [out], then stops reading. Returns false if the stream has no such entry.
     * Used to finish a download at network speed before the slower database import starts.
     */
    fun extractFeedZip(input: InputStream, out: OutputStream): Boolean {
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: return false
            val path = entry.name.replace('\\', '/')
            val dir = path.substringBeforeLast('/', "")
            if (!entry.isDirectory && path.endsWith(".zip", ignoreCase = true) && dir.substringAfterLast('/') == feedFolder) {
                zip.copyTo(out)
                return true
            }
        }
    }

    private fun readZip(zip: ZipInputStream, sink: GtfsSink, nested: Boolean) {
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.isDirectory) continue
            val path = entry.name.replace('\\', '/')
            val dir = path.substringBeforeLast('/', "")
            val base = path.substringAfterLast('/')
            val folderOk = nested || dir.isEmpty() || dir.substringAfterLast('/') == feedFolder
            when {
                base.endsWith(".zip", ignoreCase = true) && !nested && dir.substringAfterLast('/') == feedFolder ->
                    readZip(ZipInputStream(NonClosing(zip)), sink, nested = true)
                base.endsWith(".txt") && folderOk -> readFile(base, NonClosing(zip), sink)
            }
        }
    }

    private fun readFile(name: String, input: InputStream, sink: GtfsSink) {
        if (name == "shapes.txt") return ShapesReader(input, sink::shape).read()
        val table = CsvTable(InputStreamReader(input, Charsets.UTF_8))
        when (name) {
            "stops.txt" -> table.forEachRow { r ->
                sink.stop(
                    GtfsStop(
                        id = r["stop_id"],
                        name = r["stop_name"],
                        lat = r["stop_lat"].toDoubleOrNull(),
                        lon = r["stop_lon"].toDoubleOrNull(),
                        locationType = r.int("location_type") ?: 0,
                        parentStation = r.opt("parent_station"),
                        platformCode = r.opt("platform_code"),
                    ),
                )
            }
            "routes.txt" -> table.forEachRow { r ->
                sink.route(
                    GtfsRoute(
                        r["route_id"], r["route_short_name"], r["route_long_name"], r.int("route_type") ?: -1,
                        color = r.opt("route_color"),
                    ),
                )
            }
            "trips.txt" -> table.forEachRow { r ->
                sink.trip(GtfsTrip(r["trip_id"], r["route_id"], r["service_id"], r["trip_headsign"], r.int("direction_id")))
            }
            "stop_times.txt" -> table.forEachRow { r ->
                val arr = parseGtfsTime(r["arrival_time"])
                val dep = parseGtfsTime(r["departure_time"])
                if (arr != null || dep != null) {
                    sink.stopTime(
                        GtfsStopTime(
                            tripId = r["trip_id"],
                            arrival = arr ?: dep!!,
                            departure = dep ?: arr!!,
                            stopId = r["stop_id"],
                            sequence = r.int("stop_sequence") ?: 0,
                        ),
                    )
                }
                // Rows with no times are untimed stops; a later version could interpolate them.
            }
            "calendar.txt" -> table.forEachRow { r ->
                val days = DAY_COLUMNS.map { r[it] == "1" }.toBooleanArray()
                sink.calendar(GtfsCalendar(r["service_id"], days, parseDate(r["start_date"]), parseDate(r["end_date"])))
            }
            "calendar_dates.txt" -> table.forEachRow { r ->
                sink.calendarDate(GtfsCalendarDate(r["service_id"], parseDate(r["date"]), r["exception_type"] == "1"))
            }
            "transfers.txt" -> table.forEachRow { r ->
                sink.transfer(
                    GtfsTransfer(
                        r["from_stop_id"], r["to_stop_id"], r.int("transfer_type") ?: 0, r.int("min_transfer_time"),
                        fromTrip = r.opt("from_trip_id"), toTrip = r.opt("to_trip_id"),
                    ),
                )
            }
            else -> Unit // agency.txt, pathways.txt and others are not needed.
        }
    }

    /** Lets a nested reader finish an entry without closing the outer zip. */
    private class NonClosing(input: InputStream) : FilterInputStream(input) {
        override fun close() = Unit
    }

    companion object {
        const val METRO_TRAIN_FOLDER = "2"
        private val DAY_COLUMNS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
        private val DATE = DateTimeFormatter.BASIC_ISO_DATE
        fun parseDate(s: String): LocalDate = LocalDate.parse(s.trim(), DATE)
    }
}
