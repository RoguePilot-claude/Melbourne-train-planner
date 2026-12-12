package au.trainplanner.routing

/**
 * Reads Transport Victoria's GTFS Realtime feeds (Protocol Buffers) into a [LiveFeed]. Only
 * the few fields the planner uses are decoded, so this needs no protobuf library and runs
 * in plain JVM tests. The Rust core has the same reader (rust/core/src/live.rs).
 */
object LiveFeedReader {
    const val TRIP_UPDATES_URL =
        "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/metro/trip-updates"
    const val SERVICE_ALERTS_URL =
        "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/metro/service-alerts"
    const val VEHICLE_POSITIONS_URL =
        "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/metro/vehicle-positions"

    /** The portal's page names the header KeyID and its OpenAPI files name the second, so both are sent. */
    val KEY_HEADERS = listOf("KeyID", "Ocp-Apim-Subscription-Key")

    class FeedError(message: String) : Exception(message)

    private class Reader(val b: ByteArray, var i: Int = 0, val end: Int = b.size) {
        fun varint(): Long {
            var v = 0L
            var shift = 0
            while (shift < 64) {
                if (i >= end) throw FeedError("live feed: cut off")
                val byte = b[i++].toInt() and 0xFF
                v = v or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return v
                shift += 7
            }
            throw FeedError("live feed: bad number")
        }

        fun skip(n: Int) {
            if (n < 0 || n > end - i) throw FeedError("live feed: cut off")
            i += n
        }

        /** Calls [onField] with (field number, varint value or null, sub-reader or null) until the end. */
        fun each(onField: (Int, Long?, Reader?) -> Unit) {
            while (i < end) {
                val key = varint()
                val field = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> onField(field, varint(), null)
                    1 -> skip(8)
                    2 -> {
                        val n = varint()
                        if (n < 0 || n > end - i) throw FeedError("live feed: cut off")
                        val sub = Reader(b, i, i + n.toInt())
                        i += n.toInt()
                        onField(field, null, sub)
                    }
                    5 -> {
                        // fixed32 (floats such as a position): passed as its raw bits.
                        skip(4)
                        val bits = (b[i - 4].toLong() and 0xFF) or ((b[i - 3].toLong() and 0xFF) shl 8) or
                            ((b[i - 2].toLong() and 0xFF) shl 16) or ((b[i - 1].toLong() and 0xFF) shl 24)
                        onField(field, bits, null)
                    }
                    else -> throw FeedError("live feed: not a GTFS Realtime feed")
                }
            }
        }

        fun text(): String = String(b, i, end - i, Charsets.UTF_8)
    }

    /** TranslatedString: the English (or untagged) translation, else the first. */
    private fun translated(r: Reader): String {
        var first: String? = null
        var english: String? = null
        r.each { f, _, t ->
            if (f == 1 && t != null && english == null) {
                var s = ""
                var lang = ""
                t.each { f2, _, x ->
                    if (f2 == 1 && x != null) s = x.text()
                    if (f2 == 2 && x != null) lang = x.text()
                }
                if (lang.isEmpty() || lang.startsWith("en")) english = s else if (first == null) first = s
            }
        }
        return english ?: first.orEmpty()
    }

    /** Reads one feed (trip updates, alerts or both). [fetchedAt] is epoch seconds. */
    fun read(bytes: ByteArray, fetchedAt: Long = 0): LiveFeed {
        val delays = HashMap<String, TripDelay>()
        val cancelled = HashSet<String>()
        val alerts = ArrayList<LiveAlert>()
        val vehicles = ArrayList<Vehicle>()
        Reader(bytes).each { f, _, entity ->
            if (f != 2 || entity == null) return@each
            entity.each { ef, _, body ->
                when {
                    ef == 3 && body != null -> tripUpdate(body, delays, cancelled)
                    ef == 4 && body != null -> vehicle(body)?.let(vehicles::add)
                    ef == 5 && body != null -> alert(body)?.let(alerts::add)
                }
            }
        }
        return LiveFeed(fetchedAt, delays, cancelled, alerts, vehicles)
    }

    private fun vehicle(r: Reader): Vehicle? {
        var tripId = ""
        var routeId = ""
        var lat: Double? = null
        var lon: Double? = null
        var bearing: Float? = null
        var label = ""
        var timestamp = 0L
        r.each { f, v, sub ->
            when {
                f == 1 && sub != null -> sub.each { tf, _, x ->
                    if (tf == 1 && x != null) tripId = x.text()
                    if (tf == 5 && x != null) routeId = x.text()
                }
                f == 2 && sub != null -> sub.each { pf, pv, _ ->
                    if (pv != null) when (pf) {
                        1 -> lat = Float.fromBits(pv.toInt()).toDouble()
                        2 -> lon = Float.fromBits(pv.toInt()).toDouble()
                        3 -> bearing = Float.fromBits(pv.toInt())
                    }
                }
                f == 5 && v != null -> timestamp = v
                f == 8 && sub != null -> sub.each { vf, _, x ->
                    if (vf == 2 && x != null) label = x.text()
                    if (vf == 1 && x != null && label.isEmpty()) label = x.text()
                }
            }
        }
        val la = lat ?: return null
        val lo = lon ?: return null
        if (la == 0.0 && lo == 0.0) return null
        return Vehicle(tripId, routeId, la, lo, bearing, label, timestamp)
    }

    private fun tripUpdate(r: Reader, delays: MutableMap<String, TripDelay>, cancelled: MutableSet<String>) {
        var tripId = ""
        var isCancelled = false
        var next: Int? = null
        var tripLevel: Int? = null
        val byStop = LinkedHashMap<String, Int>()
        r.each { f, v, sub ->
            when {
                f == 1 && sub != null -> sub.each { tf, tv, x ->
                    if (tf == 1 && x != null) tripId = x.text()
                    if (tf == 4 && tv == 3L) isCancelled = true // CANCELED
                }
                f == 2 && sub != null -> {
                    var stop = ""
                    var d: Int? = null
                    var skipped = false
                    sub.each { uf, uv, ev ->
                        // Departure delay (3) comes after arrival delay (2), so it wins at the same stop.
                        if ((uf == 2 || uf == 3) && ev != null) ev.each { kf, kv, _ -> if (kf == 1 && kv != null) d = kv.toInt() }
                        if (uf == 4 && ev != null) stop = ev.text()
                        if (uf == 5 && uv == 1L) skipped = true // SKIPPED
                    }
                    val delay = d
                    if (delay != null && !skipped) {
                        if (next == null) next = delay
                        if (stop.isNotEmpty()) byStop[stop] = delay
                    }
                }
                f == 5 && v != null -> tripLevel = v.toInt()
            }
        }
        if (tripId.isEmpty()) return
        if (isCancelled) cancelled.add(tripId)
        val general = next ?: tripLevel
        if (general != null) delays[tripId] = TripDelay(byStop, general)
    }

    private fun alert(r: Reader): LiveAlert? {
        var header = ""
        var description = ""
        val routes = HashSet<String>()
        val stops = HashSet<String>()
        var start = 0L
        var end = 0L
        r.each { f, _, sub ->
            if (sub == null) return@each
            when (f) {
                1 -> sub.each { pf, pv, _ ->
                    if (pf == 1 && pv != null) start = pv
                    if (pf == 2 && pv != null) end = pv
                }
                5 -> sub.each { ef, _, x ->
                    if (ef == 2 && x != null) routes.add(x.text())
                    if (ef == 5 && x != null) stops.add(x.text())
                }
                10 -> header = translated(sub)
                11 -> description = translated(sub)
            }
        }
        return if (header.isEmpty()) null else LiveAlert(header, description, routes, stops, start, end)
    }

    /** Both feeds together. */
    operator fun LiveFeed.plus(o: LiveFeed): LiveFeed =
        LiveFeed(maxOf(fetchedAt, o.fetchedAt), delays + o.delays, cancelled + o.cancelled, alerts + o.alerts, vehicles + o.vehicles)
}
