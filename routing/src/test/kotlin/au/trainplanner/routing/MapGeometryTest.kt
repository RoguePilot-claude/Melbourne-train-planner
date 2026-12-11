package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The journey map: track matching and what gets drawn. The Rust port has the same tests in rust/core/src/map.rs. */
class MapGeometryTest {

    // About 1 km per 0.01 degree around Melbourne.
    private fun p(lat: Double, lon: Double) = LatLon(-37.8 + lat, 144.9 + lon)

    /** A loop: east along the bottom, up, west along the top, down again (like the City Loop). */
    private val loop = listOf(p(0.0, 0.0), p(0.0, 0.02), p(0.02, 0.02), p(0.02, 0.0), p(0.0, 0.0))

    @Test
    fun `the shortest piece of track between two stations is chosen`() {
        val shapes = TrackShapes(listOf(loop))
        // Two stations near the bottom side, in travel order: the direct piece, not round the loop.
        val track = assertNotNull(shapes.between(p(0.0005, 0.005), p(0.0005, 0.015)))
        assertTrue(track.all { it.lat < -37.8 + 0.001 }, "stays on the bottom side: $track")
        // Against the direction of travel it has to go the long way round, which is too far, so: straight line.
        assertNull(shapes.between(p(0.0005, 0.015), p(0.0005, 0.005)))
    }

    @Test
    fun `a station far from every track gets a straight line`() {
        assertNull(TrackShapes(listOf(loop)).between(p(0.0, 0.005), p(0.1, 0.1)))
    }

    @Test
    fun `simplify keeps corners and drops points on straight track`() {
        val wiggly = (0..100).map { p(0.0, it * 0.0002) } + (1..100).map { p(it * 0.0002, 0.02) }
        val simple = TrackShapes.simplify(wiggly, 10.0)
        assertEquals(listOf(wiggly.first(), p(0.0, 0.02), wiggly.last()), simple)
    }

    @Test
    fun `a journey is drawn per line with changes, walks and line colours`() {
        // Westall -> Town Hall (Cranbourne, carries on as Sunbury) -> Arden, walk to North Melbourne, Upfield train.
        val names = listOf("Westall", "Town Hall", "Arden", "North Melbourne", "Upfield")
        val stations = names.mapIndexed { i, n -> Station(i, "s$i", n, -37.8 - 0.01 * (4 - i), 144.95) }
        val trips = listOf(TripInfo(0, "c", "Cranbourne", "West Footscray"), TripInfo(1, "u", "Upfield", "Upfield"))
        val conns = listOf(
            Connection(0, 1, 100, 200, 0),
            Connection(1, 2, 200, 300, 0, line = "Sunbury"),
            Connection(3, 4, 500, 600, 1),
        )
        val tt = Timetable(
            stations, trips, conns, listOf(Footpath(2, 3, 120)),
            lineColors = mapOf("Cranbourne" to 0xFF34ACE1.toInt(), "Upfield" to 0xFFFFBE00.toInt()),
        )
        val j = Journey(listOf(Leg.Ride(0, 2, 100, 300, 0, 2), Leg.Walk(2, 3, 300, 420), Leg.Ride(3, 4, 500, 600, 1, 1)))
        val map = j.toMap(tt, shapes = null)

        assertEquals(listOf("Cranbourne", "Sunbury", null, "Upfield"), map.legs.map { it.line })
        assertEquals(listOf(MapLegKind.TRAIN, MapLegKind.TRAIN, MapLegKind.WALK, MapLegKind.TRAIN), map.legs.map { it.kind })
        assertEquals(0xFF34ACE1.toInt(), map.legs[0].color)
        assertEquals(DEFAULT_LINE_COLOR, map.legs[1].color, "no colour in the feed for Sunbury")
        // The Sunbury part starts where the Cranbourne part ends, so the line is unbroken.
        assertEquals(map.legs[0].points.last(), map.legs[1].points.first())
        val roles = map.stops.associate { it.name to it.role }
        assertEquals(
            mapOf(
                "Westall" to MapStopRole.START, "Town Hall" to MapStopRole.STOP, "Arden" to MapStopRole.CHANGE,
                "North Melbourne" to MapStopRole.CHANGE, "Upfield" to MapStopRole.END,
            ),
            roles,
        )
    }

    @Test
    fun `gtfs colours are parsed`() {
        assertEquals(0xFF34ACE1.toInt(), parseGtfsColor("34ACE1"))
        assertNull(parseGtfsColor(""))
        assertNull(parseGtfsColor("blue"))
    }
}
