package au.trainplanner.routing

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/** A point on the map, in degrees. */
data class LatLon(val lat: Double, val lon: Double)

/**
 * The railway track, from the feed's shapes.txt (simplified, see [simplify]). Finds the
 * piece of track between two stations, so a journey can be drawn along the real line
 * (round the City Loop, through the Metro Tunnel) instead of straight from station to station.
 */
class TrackShapes(shapes: List<List<LatLon>>) {
    private val shapes = shapes.filter { it.size >= 2 }
    private val lat0 = this.shapes.flatten().map { it.lat }.average().takeIf { !it.isNaN() } ?: -37.8
    private val kx = M_PER_DEG_LAT_X * cos(Math.toRadians(lat0))
    private val xs = this.shapes.map { s -> DoubleArray(s.size) { s[it].lon * kx } }
    private val ys = this.shapes.map { s -> DoubleArray(s.size) { s[it].lat * M_PER_DEG_LAT_Y } }
    /** Distance along each shape at each point, in metres. */
    private val along = this.shapes.indices.map { i ->
        val x = xs[i]
        val y = ys[i]
        val d = DoubleArray(x.size)
        for (k in 1 until x.size) d[k] = d[k - 1] + hypot(x[k] - x[k - 1], y[k] - y[k - 1])
        d
    }
    private val boxes = this.shapes.indices.map { i ->
        doubleArrayOf(xs[i].min(), ys[i].min(), xs[i].max(), ys[i].max())
    }
    private val cache = HashMap<Pair<LatLon, LatLon>, List<LatLon>?>()

    val size: Int get() = shapes.size

    /**
     * The track from [a] to [b], or null if no shape passes near both in that order with a
     * sensible length (then draw a straight line). Of all shapes that do, the shortest piece
     * wins, so a hop between neighbouring stations never goes the long way round a loop.
     */
    fun between(a: LatLon, b: LatLon): List<LatLon>? = synchronized(cache) {
        cache.getOrPut(a to b) { find(a, b) }
    }

    private fun find(a: LatLon, b: LatLon): List<LatLon>? {
        val ax = a.lon * kx
        val ay = a.lat * M_PER_DEG_LAT_Y
        val bx = b.lon * kx
        val by = b.lat * M_PER_DEG_LAT_Y
        val straight = hypot(bx - ax, by - ay)
        var best = -1
        var bestFrom = 0.0
        var bestTo = 0.0
        var bestCost = Double.MAX_VALUE
        for (s in shapes.indices) {
            val box = boxes[s]
            if (!inBox(box, ax, ay) || !inBox(box, bx, by)) continue
            val near = nearPoints(s, ax, ay)
            if (near.isEmpty()) continue
            val nearB = nearPoints(s, bx, by)
            for (pa in near) for (pb in nearB) {
                if (pb.along <= pa.along) continue
                val cost = (pb.along - pa.along) + pa.dist + pb.dist
                if (cost < bestCost) {
                    bestCost = cost
                    best = s
                    bestFrom = pa.along
                    bestTo = pb.along
                }
            }
        }
        if (best < 0) return null
        val length = bestTo - bestFrom
        if (length > max(MAX_DETOUR * straight, straight + MAX_EXTRA_METRES)) return null
        return slice(best, bestFrom, bestTo)
    }

    private fun inBox(box: DoubleArray, x: Double, y: Double) =
        x >= box[0] - NEAR_METRES && x <= box[2] + NEAR_METRES && y >= box[1] - NEAR_METRES && y <= box[3] + NEAR_METRES

    private class Near(val along: Double, val dist: Double)

    /** Where the shape passes within [NEAR_METRES] of a point: the closest spot of each pass. */
    private fun nearPoints(s: Int, px: Double, py: Double): List<Near> {
        val x = xs[s]
        val y = ys[s]
        val d = along[s]
        val out = ArrayList<Near>(2)
        var cur: Near? = null
        for (k in 0 until x.size - 1) {
            val dx = x[k + 1] - x[k]
            val dy = y[k + 1] - y[k]
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (((px - x[k]) * dx + (py - y[k]) * dy) / len2).coerceIn(0.0, 1.0)
            val dist = hypot(px - (x[k] + t * dx), py - (y[k] + t * dy))
            if (dist < NEAR_METRES) {
                val here = Near(d[k] + t * (d[k + 1] - d[k]), dist)
                if (cur == null || dist < cur.dist) cur = here
            } else if (cur != null) {
                out.add(cur)
                cur = null
            }
        }
        if (cur != null) out.add(cur)
        return out
    }

    private fun slice(s: Int, from: Double, to: Double): List<LatLon> {
        val x = xs[s]
        val y = ys[s]
        val d = along[s]
        val out = ArrayList<LatLon>()
        out.add(pointAt(s, from))
        for (k in x.indices) if (d[k] > from && d[k] < to) out.add(LatLon(y[k] / M_PER_DEG_LAT_Y, x[k] / kx))
        out.add(pointAt(s, to))
        return out
    }

    private fun pointAt(s: Int, at: Double): LatLon {
        val x = xs[s]
        val y = ys[s]
        val d = along[s]
        var k = d.binarySearch(at).let { if (it >= 0) it else -it - 2 }.coerceIn(0, x.size - 2)
        while (k < x.size - 2 && d[k + 1] < at) k++
        val seg = d[k + 1] - d[k]
        val t = if (seg == 0.0) 0.0 else ((at - d[k]) / seg).coerceIn(0.0, 1.0)
        return LatLon((y[k] + t * (y[k + 1] - y[k])) / M_PER_DEG_LAT_Y, (x[k] + t * (x[k + 1] - x[k])) / kx)
    }

    companion object {
        /** How far a station may be from its track. Big stations sit a little away from the rails. */
        const val NEAR_METRES = 250.0
        private const val MAX_DETOUR = 2.5
        private const val MAX_EXTRA_METRES = 1500.0
        private const val M_PER_DEG_LAT_Y = 110_540.0
        private const val M_PER_DEG_LAT_X = 111_320.0

        /**
         * Douglas-Peucker: drops points that are within [toleranceMetres] of the line through
         * their neighbours. A 4,000 point shape becomes about 100 with 10 m.
         */
        fun simplify(points: List<LatLon>, toleranceMetres: Double = 10.0): List<LatLon> =
            simplify(DoubleArray(points.size) { points[it].lat }, DoubleArray(points.size) { points[it].lon }, points.size, toleranceMetres)

        /** [simplify] on the first [n] entries of two arrays, which saves an object per point while reading. */
        fun simplify(lat: DoubleArray, lon: DoubleArray, n: Int, toleranceMetres: Double = 10.0): List<LatLon> {
            if (n < 3) return List(n) { LatLon(lat[it], lon[it]) }
            val kx = M_PER_DEG_LAT_X * cos(Math.toRadians(lat[0]))
            val x = DoubleArray(n) { lon[it] * kx }
            val y = DoubleArray(n) { lat[it] * M_PER_DEG_LAT_Y }
            val keep = BooleanArray(n)
            keep[0] = true
            keep[n - 1] = true
            val stack = ArrayDeque<Pair<Int, Int>>()
            stack.add(0 to n - 1)
            while (stack.isNotEmpty()) {
                val (a, b) = stack.removeLast()
                val dx = x[b] - x[a]
                val dy = y[b] - y[a]
                val len2 = dx * dx + dy * dy
                var far = -1
                var farDist2 = toleranceMetres * toleranceMetres // squared: no square roots in this hot loop
                for (i in a + 1 until b) {
                    val t = if (len2 == 0.0) 0.0 else (((x[i] - x[a]) * dx + (y[i] - y[a]) * dy) / len2).coerceIn(0.0, 1.0)
                    val ex = x[i] - x[a] - t * dx
                    val ey = y[i] - y[a] - t * dy
                    val dist2 = ex * ex + ey * ey
                    if (dist2 > farDist2) {
                        farDist2 = dist2
                        far = i
                    }
                }
                if (far > 0) {
                    keep[far] = true
                    stack.add(a to far)
                    stack.add(far to b)
                }
            }
            return (0 until n).filter { keep[it] }.map { LatLon(lat[it], lon[it]) }
        }

        /** A key that is the same for two shapes that follow the same track (to about 50 m). */
        fun signature(points: List<LatLon>): String =
            points.joinToString(";") { "${(it.lat * 2000).toLong()},${(it.lon * 2000).toLong()}" }
    }
}

enum class MapLegKind { TRAIN, BUS, WALK }

/** One line to draw: a train or bus on one line, or a walk. [color] is ARGB. */
data class MapLeg(val kind: MapLegKind, val line: String?, val color: Int, val points: List<LatLon>)

enum class MapStopRole { START, END, CHANGE, STOP }

data class MapStop(val station: Int, val name: String, val at: LatLon, val role: MapStopRole)

/** Everything needed to draw one journey on a map. */
data class JourneyMap(val legs: List<MapLeg>, val stops: List<MapStop>) {
    private val all get() = legs.flatMap { it.points } + stops.map { it.at }
    val south: Double get() = all.minOf { it.lat }
    val north: Double get() = all.maxOf { it.lat }
    val west: Double get() = all.minOf { it.lon }
    val east: Double get() = all.maxOf { it.lon }
    val isEmpty: Boolean get() = legs.isEmpty() && stops.isEmpty()
}

const val WALK_COLOR: Int = 0xFF5F6368.toInt()
/** Replacement buses are always this orange, whatever line they replace, so they stand out. */
const val BUS_COLOR: Int = 0xFFEF6C00.toInt()
const val DEFAULT_LINE_COLOR: Int = 0xFF0072CE.toInt()

/**
 * Turns a journey into lines and station markers. Each train leg follows the track (if
 * [shapes] has it) and changes colour where the train carries on as another line; walks are
 * straight lines. Stations without coordinates are left out.
 */
fun Journey.toMap(tt: Timetable, shapes: TrackShapes?): JourneyMap {
    val out = mutableListOf<MapLeg>()
    val roles = LinkedHashMap<Int, MapStopRole>()
    fun mark(station: Int, role: MapStopRole) {
        val old = roles[station]
        if (old == null || role.ordinal < old.ordinal) roles[station] = role
    }
    fun at(station: Int): LatLon? = tt.station(station).let { s ->
        if (s.lat.isNaN() || s.lon.isNaN()) null else LatLon(s.lat, s.lon)
    }

    for ((i, leg) in legs.withIndex()) {
        if (i > 0) mark(leg.from, MapStopRole.CHANGE)
        when (leg) {
            is Leg.Walk -> {
                val a = at(leg.from)
                val b = at(leg.to)
                if (a != null && b != null) out.add(MapLeg(MapLegKind.WALK, null, WALK_COLOR, listOf(a, b)))
            }
            is Leg.Ride -> {
                var line: String? = null
                var points = mutableListOf<LatLon>()
                fun flush() {
                    val l = line ?: return
                    if (points.size >= 2) {
                        val kind = if (Timetable.isReplacementBus(l)) MapLegKind.BUS else MapLegKind.TRAIN
                        val color = if (kind == MapLegKind.BUS) BUS_COLOR else tt.lineColors[l] ?: DEFAULT_LINE_COLOR
                        out.add(MapLeg(kind, l, color, points))
                    }
                }
                for (c in tt.rideConnections(leg)) {
                    val hopLine = tt.lineOf(c)
                    val a = at(c.from)
                    val b = at(c.to)
                    mark(c.to, MapStopRole.STOP)
                    if (a == null || b == null) continue
                    if (hopLine != line) {
                        flush()
                        val last = points.lastOrNull()
                        line = hopLine
                        points = mutableListOf()
                        if (last != null) points.add(last)
                    }
                    val track = shapes?.between(a, b) ?: listOf(a, b)
                    if (points.isEmpty()) points.addAll(track) else points.addAll(track.drop(1).ifEmpty { track })
                }
                flush()
            }
        }
        if (i < legs.size - 1) mark(leg.to, MapStopRole.CHANGE)
    }
    mark(legs.first().from, MapStopRole.START)
    mark(legs.last().to, MapStopRole.END)
    val stops = roles.mapNotNull { (station, role) -> at(station)?.let { MapStop(station, tt.station(station).name, it, role) } }
        .sortedByDescending { it.role.ordinal } // markers for changes and ends draw on top
    return JourneyMap(out, stops)
}

/** The train hops of a ride, in order. */
fun Timetable.rideConnections(ride: Leg.Ride): List<Connection> =
    tripConnections[ride.trip].map { connections[it] }.filter { it.departure >= ride.start && it.arrival <= ride.end }

/** Parses a GTFS colour such as "34ACE1" into ARGB, or null. */
fun parseGtfsColor(hex: String?): Int? {
    val h = hex?.trim()?.removePrefix("#") ?: return null
    if (h.length != 6) return null
    return h.toLongOrNull(16)?.let { (0xFF000000 or it).toInt() }
}
