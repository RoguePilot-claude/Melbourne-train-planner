package au.trainplanner.gtfs

/**
 * A walk between two stations that the planner may use, given by station name so it
 * survives GTFS id changes. The timetable data may or may not include these links; the
 * app adds them so they are always there and easy to adjust.
 */
data class WalkingLink(
    val stationA: String,
    val stationB: String,
    val seconds: Int,
    val source: String = "",
)

object WalkingLinks {
    /**
     * Defaults, from Transport Victoria pages read on 11 December 2026:
     *  - "It takes about four minutes to walk across each concourse" (State Library to
     *    Melbourne Central, Town Hall to Flinders Street):
     *    https://transport.vic.gov.au/help-and-support/other-public-transport-help/city-loop-and-metro-tunnel-stations
     *  - North Melbourne to Arden, 8 minutes:
     *    https://transport.vic.gov.au/news-and-resources/projects-hub/greater-melbourne/metro-tunnel/more-ways-to-move/craigieburn-upfield
     * Time them yourself and edit assets/walking_links.txt if they feel off.
     */
    val DEFAULTS = listOf(
        WalkingLink("Melbourne Central", "State Library", 240, "Transport Victoria, about 4 min"),
        WalkingLink("Flinders Street", "Town Hall", 240, "Transport Victoria, about 4 min"),
        WalkingLink("North Melbourne", "Arden", 480, "Transport Victoria, 8 min"),
    )

    /**
     * Parses lines of "Station A | Station B | seconds | note". Blank lines and lines
     * starting with # are ignored.
     */
    fun parse(text: String): List<WalkingLink> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            val parts = line.split('|').map { it.trim() }
            val secs = parts.getOrNull(2)?.toIntOrNull()
            if (parts.size < 3 || secs == null) null
            else WalkingLink(parts[0], parts[1], secs, parts.getOrElse(3) { "" })
        }
        .toList()
}
