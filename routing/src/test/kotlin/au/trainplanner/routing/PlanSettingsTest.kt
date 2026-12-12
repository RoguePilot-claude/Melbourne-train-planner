package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The Settings tab: change cut-off, extra change time and walking pace. */
class PlanSettingsTest {
    private fun hm(h: Int, m: Int) = h * 3600 + m * 60

    // Westall -> Town Hall, walk 4 min to Flinders Street, Upfield train at 8:40 or 9:10.
    private fun timetable(): Timetable {
        val stations = listOf(
            Station(0, "WTL", "Westall"), Station(1, "THL", "Town Hall"),
            Station(2, "FSS", "Flinders Street"), Station(3, "UFD", "Upfield"),
        )
        val trips = listOf(
            TripInfo(0, "cbe1", "Cranbourne", "Town Hall"),
            TripInfo(1, "ufd1", "Upfield", "Upfield"),
            TripInfo(2, "ufd2", "Upfield", "Upfield"),
        )
        val conns = listOf(
            Connection(0, 1, hm(8, 0), hm(8, 30), 0),
            Connection(2, 3, hm(8, 35), hm(9, 5), 1),
            Connection(2, 3, hm(9, 5), hm(9, 35), 2),
        )
        return Timetable(stations, trips, conns, listOf(Footpath(1, 2, 240)))
    }

    @Test
    fun `choices step round and odd values fall back`() {
        assertEquals(45, PlanSettings.nextChoice(PlanSettings.CUTOFF_CHOICES, 30))
        assertEquals(15, PlanSettings.nextChoice(PlanSettings.CUTOFF_CHOICES, 60))
        assertEquals(15, PlanSettings.nextChoice(PlanSettings.CUTOFF_CHOICES, 7))
        assertEquals(PlanSettings(), PlanSettings(cutoffMinutes = 7, extraChangeMinutes = 9, walkPercent = 3).checked())
    }

    @Test
    fun `default settings keep the timetable`() {
        val tt = timetable()
        assertSame(tt, tt.tuned(PlanSettings()))
    }

    @Test
    fun `slower walking misses a tight change and extra change time is added`() {
        val tt = timetable()
        val normal = Planner(tt).fastest(0, 3, hm(7, 55))!!
        assertEquals(hm(9, 5), normal.arrival, "4 minute walk makes the 8:35")

        val slow = tt.tuned(PlanSettings(walkPercent = 150, extraChangeMinutes = 2))
        assertEquals(360, slow.walkSeconds(1, 2))
        assertEquals(360, slow.walkSeconds(2, 1))
        assertEquals(tt.minChangeSeconds[1] + 120, slow.minChangeSeconds[1])
        assertEquals("Town Hall", slow.stationByName("town hall")?.name)
        assertEquals(hm(9, 35), Planner(slow).fastest(0, 3, hm(7, 55))!!.arrival, "a 6 minute walk misses it")
        assertNull(Planner(slow).fastest(0, 3, hm(9, 10)))
    }
}
