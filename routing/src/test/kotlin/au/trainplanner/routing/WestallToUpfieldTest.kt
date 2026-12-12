package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tom's main trip, Westall to Upfield, on a made-up network (times invented):
 *
 * - Pakenham and Cranbourne trains, citybound through the Metro Tunnel:
 *   Westall, Clayton, Caulfield, Anzac, Town Hall, State Library, Parkville, Arden.
 * - Frankston trains from Caulfield into the City Loop:
 *   Caulfield, Richmond, Parliament, Melbourne Central, Flagstaff, Southern Cross, Flinders Street.
 * - Upfield trains out of the loop:
 *   Flinders Street, Parliament, Melbourne Central, Flagstaff, North Melbourne, Coburg, Upfield.
 * - Walks: State Library to Melbourne Central 4 min, Town Hall to Flinders Street 4 min,
 *   Arden to North Melbourne 8 min.
 */
class WestallToUpfieldTest {

    private val names = listOf(
        "Westall", "Clayton", "Caulfield", "Richmond", "Anzac", "Town Hall", "State Library", "Parkville",
        "Arden", "Parliament", "Melbourne Central", "Flagstaff", "Southern Cross", "Flinders Street",
        "North Melbourne", "Coburg", "Upfield",
    )

    private fun id(name: String) = names.indexOf(name).also { require(it >= 0) { name } }
    private fun hm(h: Int, m: Int) = h * 3600 + m * 60

    private val tt: Timetable = run {
        val trips = mutableListOf<TripInfo>()
        val conns = mutableListOf<Connection>()
        fun addTrip(line: String, start: Int, stops: List<Pair<String, Int>>) {
            val t = trips.size
            trips.add(TripInfo(t, "$line-$start", line, stops.last().first))
            stops.zipWithNext().forEach { (a, b) ->
                conns.add(Connection(id(a.first), id(b.first), start + a.second * 60, start + b.second * 60, t))
            }
        }
        val tunnel = listOf(
            "Westall" to 0, "Clayton" to 3, "Caulfield" to 13, "Anzac" to 21, "Town Hall" to 27,
            "State Library" to 29, "Parkville" to 31, "Arden" to 33,
        )
        for (m in 0..90 step 10) addTrip("Pakenham", hm(8, 0) + m * 60, tunnel)
        for (m in 5..95 step 10) addTrip("Cranbourne", hm(8, 0) + m * 60, tunnel)
        val frankston = listOf(
            "Caulfield" to 0, "Richmond" to 8, "Parliament" to 11, "Melbourne Central" to 13,
            "Flagstaff" to 15, "Southern Cross" to 17, "Flinders Street" to 20,
        )
        for (m in 8..98 step 10) addTrip("Frankston", hm(8, 0) + m * 60, frankston)
        val upfield = listOf(
            "Flinders Street" to 0, "Parliament" to 3, "Melbourne Central" to 5, "Flagstaff" to 7,
            "North Melbourne" to 11, "Coburg" to 23, "Upfield" to 29,
        )
        for (m in listOf(10, 30, 50, 70)) addTrip("Upfield", hm(8, 0) + m * 60, upfield)
        val walks = listOf(
            Footpath(id("State Library"), id("Melbourne Central"), 240),
            Footpath(id("Town Hall"), id("Flinders Street"), 240),
            Footpath(id("Arden"), id("North Melbourne"), 480),
        )
        Timetable(names.mapIndexed { i, n -> Station(i, "s$i", n) }, trips, conns, walks)
    }
    private val planner = Planner(tt)
    private val westall get() = id("Westall")
    private val upfield get() = id("Upfield")
    private val leave = hm(7, 58)

    private val viaStateLibrary get() = Interchange(id("State Library"), id("Melbourne Central"))
    private val viaTownHall get() = Interchange(id("Town Hall"), id("Flinders Street"))
    private val viaArden get() = Interchange(id("Arden"), id("North Melbourne"))
    private val viaCaulfield get() = Interchange(id("Caulfield"), id("Caulfield"), boardLine = "Frankston")

    @Test
    fun `suggestions cover the tunnel walks and Caulfield onto Frankston`() {
        val ics = planner.suggestInterchanges(westall, upfield).toSet()
        assertTrue(viaStateLibrary in ics)
        assertTrue(viaTownHall in ics)
        assertTrue(viaArden in ics)
        assertTrue(viaCaulfield in ics)
    }

    @Test
    fun `fastest prefers one change over two when they arrive together`() {
        val j = assertNotNull(planner.fastest(westall, upfield, leave))
        assertEquals(hm(8, 59), j.arrival, j.describe(tt))
        // The Caulfield/Frankston route also arrives 08:59 but needs two changes.
        assertEquals(1, j.changes, j.describe(tt))
    }

    @Test
    fun `Caulfield onto a Frankston train then an Upfield train in the loop`() {
        val j = assertNotNull(planner.via(westall, upfield, leave, viaCaulfield))
        assertEquals(hm(8, 59), j.arrival, j.describe(tt))
        assertEquals(2, j.changes)
        assertEquals(listOf("Pakenham", "Frankston", "Upfield"), j.rides.map { tt.trips[it.trip].lineName })
        assertEquals(id("Caulfield"), j.rides[0].to)
    }

    @Test
    fun `without a line, a Caulfield change may just take the next tunnel train`() {
        val anyLine = Interchange(id("Caulfield"), id("Caulfield"))
        val j = assertNotNull(planner.via(westall, upfield, leave, anyLine))
        assertEquals(id("Caulfield"), j.rides[0].to)
        assertTrue(j.changes >= 1)
    }

    @Test
    fun `Town Hall to Flinders Street misses the Upfield train by a minute`() {
        val j = assertNotNull(planner.via(westall, upfield, leave, viaTownHall))
        // Town Hall 08:27, Flinders Street 08:31, the 08:30 Upfield train has gone.
        assertEquals(hm(9, 19), j.arrival, j.describe(tt))
    }

    @Test
    fun `two pinned changes in order`() {
        val viaFlinders = Interchange(id("Flinders Street"), id("Flinders Street"))
        val j = assertNotNull(planner.via(westall, upfield, leave, listOf(viaCaulfield, viaFlinders)))
        assertEquals(listOf(id("Caulfield") to id("Caulfield"), id("Flinders Street") to id("Flinders Street")), j.interchanges)
        // Frankston train reaches Flinders Street 08:38; next Upfield train 08:50.
        assertEquals(hm(9, 19), j.arrival, j.describe(tt))
    }

    @Test
    fun `comparison is sorted by arrival then changes`() {
        val rows = planner.compare(westall, upfield, leave)
        val labels = rows.map { it.label }
        assertEquals("Fastest", labels.first())
        val body = rows.drop(1).filter { it.journey != null }
        val keys = body.map { it.journey!!.arrival to it.journey.changes }
        assertEquals(keys.sortedWith(compareBy({ it.first }, { it.second })), keys)
        assertTrue(rows.any { it.interchanges == listOf(viaCaulfield) })
        val sl = assertNotNull(rows.single { it.interchanges == listOf(viaStateLibrary) }.journey)
        assertEquals(hm(8, 59), sl.arrival)
        assertEquals(1, sl.changes)
    }

    @Test
    fun `comparison only lists changes that work within a reasonable time`() {
        val rows = planner.compare(westall, upfield, leave)
        val fastest = assertNotNull(rows.first().journey).arrival
        assertTrue(rows.all { it.journey != null }, "every row is a trip that works")
        assertTrue(rows.all { it.journey!!.arrival <= fastest + REASONABLE_EXTRA_MINUTES * 60 })
        // A tighter limit keeps only the options that arrive with the fastest.
        val tight = planner.compare(westall, upfield, leave, maxExtraMinutes = 0)
        assertTrue(tight.all { it.journey!!.arrival == fastest })
        assertTrue(tight.size < rows.size, rows.map { it.label + " " + it.journey?.arrival }.toString())
    }

    @Test
    fun `a pinned line can't be dodged by walking away first`() {
        // Before the fix, "board an Upfield train at Town Hall" walked to Flinders Street and
        // caught one there. No Upfield train leaves Town Hall, so there is no such trip.
        val j = ConnectionScanRouter(tt).earliestArrival(id("Town Hall"), upfield, hm(8, 0), firstLine = "Upfield")
        assertEquals(null, j)
    }
}
