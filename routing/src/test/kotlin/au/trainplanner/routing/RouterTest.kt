package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Two cases the first router got wrong on the real timetable, each on a tiny made-up network.
 * The Rust port has the same tests in rust/core/src/planner.rs.
 */
class RouterTest {

    private val names = listOf("Westall", "Town Hall", "Flinders Street", "Arden", "North Melbourne", "Upfield")
    private fun id(name: String) = names.indexOf(name).also { require(it >= 0) { name } }
    private fun hm(h: Int, m: Int) = h * 3600 + m * 60

    private class Net(val id: (String) -> Int) {
        val trips = mutableListOf<TripInfo>()
        val conns = mutableListOf<Connection>()
        fun add(line: String, start: Int, vararg stops: Pair<String, Int>) {
            val t = trips.size
            trips.add(TripInfo(t, "$line-$start", line, stops.last().first))
            stops.toList().zipWithNext().forEach { (a, b) ->
                conns.add(Connection(id(a.first), id(b.first), start + a.second * 60, start + b.second * 60, t))
            }
        }
    }

    private fun network(walks: List<Triple<String, String, Int>>, build: Net.() -> Unit): Timetable {
        val net = Net(::id).apply(build)
        val paths = walks.map { (a, b, s) -> Footpath(id(a), id(b), s) }
        return Timetable(names.mapIndexed { i, n -> Station(i, "s$i", n) }, net.trips, net.conns, paths)
    }

    private fun lines(tt: Timetable, j: Journey) = j.legs.filterIsInstance<Leg.Ride>().map { tt.trips[it.trip].lineName }

    @Test
    fun `walking in can beat a train that arrives earlier but needs a change`() {
        // A train reaches Flinders Street at 8:31 but, with the 3 minute change, is ready at 8:34.
        // Walking from Town Hall arrives at 8:33, in time for the 8:33 Upfield train.
        val tt = network(listOf(Triple("Town Hall", "Flinders Street", 240))) {
            add("Sunbury", hm(8, 0), "Westall" to 0, "Town Hall" to 29)
            add("Frankston", hm(8, 0), "Westall" to 0, "Flinders Street" to 31)
            add("Upfield", hm(8, 33), "Flinders Street" to 0, "Upfield" to 27)
            add("Upfield", hm(9, 0), "Flinders Street" to 0, "Upfield" to 27)
        }
        val j = assertNotNull(Planner(tt).fastest(id("Westall"), id("Upfield"), hm(7, 58)))
        assertEquals(hm(9, 0), j.arrival, j.describe(tt))
        assertEquals(listOf("Sunbury", "Upfield"), lines(tt, j))
    }

    @Test
    fun `fastest uses the fewest trains among equal arrivals`() {
        // Changing to a Williamstown train reaches North Melbourne first (8:42), but the walk from
        // Arden (8:45) catches the same 9:00 Upfield train with one train fewer.
        val walks = listOf(Triple("Town Hall", "Flinders Street", 240), Triple("Arden", "North Melbourne", 480))
        val tt = network(walks) {
            add("Pakenham", hm(8, 0), "Westall" to 0, "Town Hall" to 30, "Arden" to 37)
            add("Williamstown", hm(8, 36), "Flinders Street" to 0, "North Melbourne" to 6)
            add("Upfield", hm(9, 0), "North Melbourne" to 0, "Upfield" to 30)
        }
        val j = assertNotNull(Planner(tt).fastest(id("Westall"), id("Upfield"), hm(7, 58)))
        assertEquals(hm(9, 30), j.arrival, j.describe(tt))
        assertEquals(listOf("Pakenham", "Upfield"), lines(tt, j), j.describe(tt))
    }
}
