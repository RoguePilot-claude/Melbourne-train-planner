package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A made-up slice of the Melbourne network, enough to test the planner. The times are
 * invented, not the real timetable.
 *
 * Upfield trains: Upfield, Coburg, North Melbourne, Flagstaff, Melbourne Central,
 * Parliament, Flinders Street.
 * Pakenham and Cranbourne trains through the Metro Tunnel: Arden, Parkville, State Library,
 * Town Hall, Anzac, Caulfield, Clayton, Westall.
 * Walks: Melbourne Central to State Library 4 min, Flinders Street to Town Hall 4 min,
 * North Melbourne to Arden 8 min.
 */
class PlannerTest {

    private val names = listOf(
        "Upfield", "Coburg", "North Melbourne", "Flagstaff", "Melbourne Central", "Parliament",
        "Flinders Street", "Arden", "Parkville", "State Library", "Town Hall", "Anzac",
        "Caulfield", "Clayton", "Westall",
    )

    private fun id(name: String) = names.indexOf(name).also { require(it >= 0) { name } }

    private fun hm(h: Int, m: Int) = h * 3600 + m * 60

    private fun network(): Timetable {
        val trips = mutableListOf<TripInfo>()
        val conns = mutableListOf<Connection>()

        fun addTrip(line: String, headsign: String, start: Int, stops: List<Pair<String, Int>>) {
            val t = trips.size
            trips.add(TripInfo(t, "$line-$start", line, headsign))
            stops.zipWithNext().forEach { (a, b) ->
                conns.add(Connection(id(a.first), id(b.first), start + a.second * 60, start + b.second * 60, t))
            }
        }

        val upfield = listOf(
            "Upfield" to 0, "Coburg" to 6, "North Melbourne" to 18, "Flagstaff" to 21,
            "Melbourne Central" to 23, "Parliament" to 25, "Flinders Street" to 28,
        )
        for (m in listOf(0, 20, 40)) addTrip("Upfield", "Flinders Street", hm(8, m), upfield)

        val tunnel = listOf(
            "Arden" to 0, "Parkville" to 2, "State Library" to 4, "Town Hall" to 6, "Anzac" to 9,
            "Caulfield" to 17, "Clayton" to 27, "Westall" to 30,
        )
        for (m in 0..90 step 10) addTrip("Pakenham", "Pakenham", hm(8, 0) + m * 60, tunnel)
        for (m in 5..95 step 10) addTrip("Cranbourne", "Cranbourne", hm(8, 0) + m * 60, tunnel)

        val walks = listOf(
            Footpath(id("Melbourne Central"), id("State Library"), 240),
            Footpath(id("Flinders Street"), id("Town Hall"), 240),
            Footpath(id("North Melbourne"), id("Arden"), 480),
        )
        val stations = names.mapIndexed { i, n -> Station(i, "s$i", n) }
        return Timetable(stations, trips, conns, walks)
    }

    private val tt = network()
    private val planner = Planner(tt)

    @Test
    fun `fastest trip from Upfield to Westall changes at Melbourne Central for State Library`() {
        val j = assertNotNull(planner.fastest(id("Upfield"), id("Westall"), hm(7, 55)))
        assertEquals(hm(8, 55), j.arrival, j.describe(tt))
        assertEquals(1, j.changes)
        assertEquals(listOf(id("Melbourne Central") to id("State Library")), j.interchanges)
        assertEquals(240, j.walkSeconds)
        assertEquals("Cranbourne", tt.trips[j.rides.last().trip].lineName)
    }

    @Test
    fun `pinning Flinders Street to Town Hall gives the slower option`() {
        val ic = Interchange(id("Flinders Street"), id("Town Hall"))
        val j = assertNotNull(planner.via(id("Upfield"), id("Westall"), hm(7, 55), ic))
        assertEquals(listOf(id("Flinders Street") to id("Town Hall")), j.interchanges)
        assertEquals(hm(8, 28), j.rides.first().end)
        assertEquals(hm(9, 0), j.arrival, j.describe(tt))
        // Arrive Town Hall 08:32, next train 08:36.
        assertEquals(4 * 60, j.waitSeconds)
    }

    @Test
    fun `pinning North Melbourne to Arden walks eight minutes`() {
        val ic = Interchange(id("North Melbourne"), id("Arden"))
        val j = assertNotNull(planner.via(id("Upfield"), id("Westall"), hm(7, 55), ic))
        assertEquals(480, j.walkSeconds)
        assertEquals(hm(9, 0), j.arrival, j.describe(tt))
    }

    @Test
    fun `suggested interchanges include all three city links`() {
        val ics = planner.suggestInterchanges(id("Upfield"), id("Westall")).toSet()
        assertTrue(Interchange(id("Melbourne Central"), id("State Library")) in ics)
        assertTrue(Interchange(id("Flinders Street"), id("Town Hall")) in ics)
        assertTrue(Interchange(id("North Melbourne"), id("Arden")) in ics)
    }

    @Test
    fun `comparison puts the fastest change first instead of a separate Fastest row`() {
        val rows = planner.compare(id("Upfield"), id("Westall"), hm(7, 55))
        val best = assertNotNull(planner.fastest(id("Upfield"), id("Westall"), hm(7, 55)))
        assertTrue(rows.none { it.label == "Fastest" })
        assertEquals(listOf(Interchange(id("Melbourne Central"), id("State Library"))), rows.first().interchanges)
        assertTrue(rows.first().fastest)
        assertEquals(1, rows.count { it.fastest })
        assertEquals(1, rows.count { it.journey?.legs == best.legs }, "the fastest trip is listed once")
        val arrivals = rows.mapNotNull { it.journey?.arrival }
        assertEquals(arrivals.sorted(), arrivals)
    }

    @Test
    fun `a direct train gets its own row at the top`() {
        val rows = planner.compare(id("Upfield"), id("Flinders Street"), hm(7, 55))
        assertEquals("Direct, no change", rows.first().label)
        assertTrue(rows.first().fastest)
        assertEquals(0, rows.first().journey?.changes)
    }

    @Test
    fun `staying on the same train needs no change`() {
        val j = assertNotNull(planner.fastest(id("Upfield"), id("Flinders Street"), hm(7, 55)))
        assertEquals(0, j.changes)
        assertEquals(6, j.rides.single().stops)
        assertEquals(hm(8, 28), j.arrival)
    }

    @Test
    fun `minimum change time is respected at a single station`() {
        val stations = listOf(Station(0, "a", "A"), Station(1, "b", "B"), Station(2, "c", "C"))
        val trips = listOf(TripInfo(0, "t0", "L1", "B"), TripInfo(1, "t1", "L2", "C"), TripInfo(2, "t2", "L2", "C"))
        val conns = listOf(
            Connection(0, 1, hm(8, 0), hm(8, 10), 0),
            Connection(1, 2, hm(8, 11), hm(8, 20), 1), // only 1 minute to change: too tight
            Connection(1, 2, hm(8, 20), hm(8, 29), 2),
        )
        val small = Timetable(stations, trips, conns, emptyList())
        val j = assertNotNull(Planner(small).fastest(0, 2, hm(7, 59)))
        assertEquals(hm(8, 29), j.arrival)
    }

    @Test
    fun `no trip after the last train`() {
        assertNull(planner.fastest(id("Upfield"), id("Westall"), hm(23, 0)))
    }

    @Test
    fun `station names match without the word station`() {
        val tt2 = Timetable(
            listOf(Station(0, "x", "Flinders Street Railway Station"), Station(1, "y", "Town Hall Station")),
            emptyList(), emptyList(), emptyList(),
        )
        assertEquals(0, tt2.stationByName("Flinders Street")?.index)
        assertEquals(1, tt2.stationByName("town hall")?.index)
    }
}
