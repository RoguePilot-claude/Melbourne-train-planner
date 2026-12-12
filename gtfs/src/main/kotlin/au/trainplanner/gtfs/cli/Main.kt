package au.trainplanner.gtfs.cli

import au.trainplanner.gtfs.GtfsReader
import au.trainplanner.gtfs.InMemoryGtfs
import au.trainplanner.gtfs.TimetableBuilder
import au.trainplanner.gtfs.WalkingLinks
import au.trainplanner.routing.Interchange
import au.trainplanner.routing.JourneyMap
import au.trainplanner.routing.LatLon
import au.trainplanner.routing.TrackShapes
import au.trainplanner.routing.toMap
import au.trainplanner.routing.Planner
import au.trainplanner.routing.RouteOption
import au.trainplanner.routing.label
import au.trainplanner.routing.describe
import au.trainplanner.routing.toClock
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import kotlin.system.exitProcess

/**
 * Desktop check of the planner against the real timetable, no phone needed:
 *
 *   ./gradlew :gtfs:run --args="/path/to/gtfs.zip Westall Upfield 08:00 2026-12-14"
 *
 * Station names with spaces go in single quotes inside the --args string:
 *   --args="gtfs.zip Westall Upfield 08:00 2026-12-14 --via 'Caulfield:Frankston;Flinders Street'"
 *
 * --via pins changes in order, separated by ";". "Station:Line" means change there onto
 * that line; "A>B" means get off at A and walk to B (for example "Town Hall>Flinders Street").
 * The zip can be the full Transport Victoria download or the inner metro train zip.
 * --links FILE uses your own walking_links.txt instead of the defaults.
 * --map FILE writes the first option's journey as GeoJSON (what the app draws) and reports
 * how many of the day's station-to-station hops follow the track from shapes.txt.
 */
fun main(rawArgs: Array<String>) {
    val args = rawArgs.toMutableList()
    fun option(name: String): String? {
        val i = args.indexOf(name)
        if (i < 0 || i + 1 >= args.size) return null
        return args[i + 1].also { args.removeAt(i + 1); args.removeAt(i) }
    }
    val viaSpec = option("--via")
    val linksFile = option("--links")
    val mapFile = option("--map")
    if (args.size < 3) {
        System.err.println(
            "Usage: <gtfs.zip> <from station> <to station> [HH:mm] [yyyy-mm-dd] " +
                "[--via 'Station:Line;A>B'] [--links walking_links.txt]",
        )
        exitProcess(2)
    }
    val zip = File(args[0])
    val time = args.getOrNull(3)?.let(LocalTime::parse) ?: LocalTime.now()
    val date = args.getOrNull(4)?.let(LocalDate::parse) ?: LocalDate.now()
    val links = linksFile?.let { WalkingLinks.parse(File(it).readText()) } ?: WalkingLinks.DEFAULTS

    val started = System.currentTimeMillis()
    val gtfs = InMemoryGtfs()
    zip.inputStream().buffered().use { GtfsReader().read(it, gtfs) }
    println("Read ${gtfs.stops.size} stops, ${gtfs.trips.size} trips, ${gtfs.stopTimes.size} stop times " +
        "in ${(System.currentTimeMillis() - started) / 1000}s")

    val build = TimetableBuilder.build(gtfs, date, links)
    val tt = build.timetable
    build.warnings.forEach { println("Warning: $it") }
    println("$date: ${tt.trips.size} trips, ${tt.connections.size} connections, ${tt.stations.size} stations")

    fun find(name: String) = tt.stationByName(name) ?: run {
        val close = tt.stations.filter { it.name.contains(name, ignoreCase = true) }.map { it.name }
        System.err.println("No station called \"$name\". Close matches: ${close.take(10)}")
        exitProcess(1)
    }
    val from = find(args[1])
    val to = find(args[2])

    val planner = Planner(tt)
    val pinned = viaSpec?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { part ->
        val line = part.substringAfter(':', "").trim().ifEmpty { null }
        val stations = part.substringBefore(':')
        val alight = find(stations.substringBefore('>').trim())
        val board = find(stations.substringAfter('>', stations).trim())
        Interchange(alight.index, board.index, line)
    }
    val rows = if (pinned == null) {
        planner.compare(from.index, to.index, time.toSecondOfDay())
    } else {
        listOf(
            RouteOption("Fastest", emptyList(), planner.fastest(from.index, to.index, time.toSecondOfDay()), fastest = true),
            RouteOption(pinned.label(tt), pinned, planner.via(from.index, to.index, time.toSecondOfDay(), pinned)),
        )
    }
    println("\n${from.name} to ${to.name}, leaving after $time on $date\n")
    for (r in rows) {
        val j = r.journey
        println("== ${r.label}${if (r.fastest && r.label != "Fastest") "  (fastest)" else ""}")
        if (j == null) println("   no service") else println(j.describe(tt).prependIndent("   "))
        println()
    }
    rows.firstOrNull()?.journey?.let { println("Fastest arrives ${it.arrival.toClock()}") }

    if (mapFile != null) {
        val shapes = TrackShapes(gtfs.shapes)
        val t0 = System.currentTimeMillis()
        val hops = tt.connections.map { it.from to it.to }.distinct()
        var straight = 0
        val detours = mutableListOf<Pair<Double, String>>()
        fun metres(p: LatLon, q: LatLon) = Math.hypot((q.lat - p.lat) * 110_540, (q.lon - p.lon) * 88_000)
        for ((a, b) in hops) {
            val sa = tt.station(a)
            val sb = tt.station(b)
            val pa = LatLon(sa.lat, sa.lon)
            val pb = LatLon(sb.lat, sb.lon)
            val track = shapes.between(pa, pb)
            if (track == null) {
                straight++
                if (straight <= 15) println("Straight line: ${sa.name} -> ${sb.name}")
            } else {
                val along = track.zipWithNext().sumOf { (p, q) -> metres(p, q) }
                detours += along / metres(pa, pb).coerceAtLeast(1.0) to
                    "${sa.name} -> ${sb.name}: %.0f m of track, %.0f m apart".format(along, metres(pa, pb))
            }
        }
        detours.sortedByDescending { it.first }.take(8).forEach { println("Longest detour: ${it.second}") }
        println("Map: ${shapes.size} track shapes; ${hops.size - straight} of ${hops.size} hops follow the track " +
            "(${System.currentTimeMillis() - t0} ms)")
        val map = rows.firstOrNull()?.journey?.toMap(tt, shapes)
        if (map != null) File(mapFile).writeText(map.toGeoJson())
    }
}

/** The map as GeoJSON: one LineString per leg, one Point per station marker. */
fun JourneyMap.toGeoJson(): String = buildString {
    fun q(s: String) = "\"" + s.replace("\"", "\\\"") + "\""
    fun color(c: Int) = q("#%06X".format(c and 0xFFFFFF))
    append("{\"type\":\"FeatureCollection\",\"features\":[")
    val parts = legs.map { leg ->
        "{\"type\":\"Feature\",\"properties\":{\"kind\":${q(leg.kind.name.lowercase())},\"line\":${q(leg.line ?: "")}," +
            "\"color\":${color(leg.color)}},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[" +
            leg.points.joinToString(",") { "[%.6f,%.6f]".format(it.lon, it.lat) } + "]}}"
    } + stops.map { s ->
        "{\"type\":\"Feature\",\"properties\":{\"name\":${q(s.name)},\"role\":${q(s.role.name.lowercase())}}," +
            "\"geometry\":{\"type\":\"Point\",\"coordinates\":[%.6f,%.6f]}}".format(s.at.lon, s.at.lat)
    }
    append(parts.joinToString(","))
    append("]}")
}
