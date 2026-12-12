package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Live delays, cancellations and alerts applied to a planned trip, and saved trips. */
class LiveTest {
    private fun hm(h: Int, m: Int) = h * 3600 + m * 60

    // Westall -(Cranbourne train)-> Town Hall, walk 4 min to Flinders Street, Upfield train on.
    // The Upfield leg is a replacement bus in the bus test.
    private fun timetable(busLine: Boolean = false): Timetable {
        val stations = listOf(
            Station(0, "WTL", "Westall"), Station(1, "THL", "Town Hall"),
            Station(2, "FSS", "Flinders Street"), Station(3, "UFD", "Upfield"),
        )
        val second = if (busLine) "Upfield replacement bus" else "Upfield"
        val trips = listOf(TripInfo(0, "cbe1", "Cranbourne", "Town Hall"), TripInfo(1, "ufd1", second, "Upfield"))
        val conns = listOf(
            Connection(0, 1, hm(8, 0), hm(8, 30), 0),
            Connection(2, 3, hm(8, 40), hm(9, 10), 1),
        )
        return Timetable(stations, trips, conns, listOf(Footpath(1, 2, 240))).apply {
            stopStation = mapOf("WTL" to 0, "THL" to 1, "THL-P1" to 1, "FSS" to 2, "FSS-P5" to 2, "UFD" to 3)
            routeLine = mapOf("r-cbe" to "Cranbourne", "r-ufd" to "Upfield", "r-sun" to "Sunbury")
        }
    }

    private val journey = Journey(
        listOf(
            Leg.Ride(0, 1, hm(8, 0), hm(8, 30), trip = 0, stops = 1),
            Leg.Walk(1, 2, hm(8, 30), hm(8, 34)),
            Leg.Ride(2, 3, hm(8, 40), hm(9, 10), trip = 1, stops = 1),
        ),
    )

    @Test
    fun `nothing live means nothing to say`() {
        val live = journey.live(timetable(), LiveFeed(fetchedAt = 0))
        assertEquals("", live.summary)
        assertEquals(LiveLevel.NONE, live.level)
        assertNull(live.liveArrival)
        assertEquals(3, live.legs.size)
    }

    @Test
    fun `on time trains say so`() {
        val feed = LiveFeed(0, delays = mapOf("cbe1" to TripDelay(next = 20), "ufd1" to TripDelay(next = 0)))
        val live = journey.live(timetable(), feed)
        assertEquals("On time", live.legs[0].note)
        assertEquals("Running on time", live.summary)
        assertEquals(hm(9, 10), live.liveArrival)
    }

    @Test
    fun `a late last train moves the arrival and the delay where you board counts`() {
        // The Upfield train is 2 min late at Upfield-bound stops generally, 7 min at Flinders Street.
        val feed = LiveFeed(0, delays = mapOf("ufd1" to TripDelay(byStop = mapOf("FSS-P5" to 420, "UFD" to 420), next = 120)))
        val live = journey.live(timetable(), feed)
        assertEquals("Running about 7 min late", live.legs[2].note)
        assertEquals(LiveLevel.LATE, live.level)
        assertEquals(hm(9, 17), live.liveArrival)
        assertEquals("Arrives about 09:17, 7 min late", live.summary)
    }

    @Test
    fun `a late first train that makes you miss the change is flagged`() {
        // Due at Town Hall 08:30, walk 4 min, Upfield train at 08:40: 8 min late misses it.
        val feed = LiveFeed(0, delays = mapOf("cbe1" to TripDelay(next = 480), "ufd1" to TripDelay(next = 0)))
        val live = journey.live(timetable(), feed)
        assertTrue(live.missedChange)
        assertEquals(LiveLevel.PROBLEM, live.level)
        assertTrue(live.legs[2].note.startsWith("You may miss this one"), live.legs[2].note)
        assertEquals("Delays may make you miss a change", live.summary)
        // 4 minutes late still makes it.
        val ok = journey.live(timetable(), feed.copy(delays = mapOf("cbe1" to TripDelay(next = 240))))
        assertFalse(ok.missedChange)
    }

    @Test
    fun `cancelled trains and joined trip ids`() {
        val live = journey.live(timetable(), LiveFeed(0, cancelled = setOf("ufd1")))
        assertTrue(live.cancelled)
        assertEquals("Cancelled", live.legs[2].note)
        assertEquals("A train on this trip is cancelled", live.summary)
        assertEquals(listOf("a", "b"), realtimeTripIds("a+b@prev"))
    }

    @Test
    fun `alerts about the lines and stations used, and only while they are on`() {
        val feed = LiveFeed(
            fetchedAt = 1000,
            alerts = listOf(
                LiveAlert("Upfield line: buses replace trains", routeIds = setOf("r-ufd")),
                LiveAlert("Lift out of order at Town Hall", stopIds = setOf("THL-P1")),
                LiveAlert("Sunbury line works", routeIds = setOf("r-sun")),
                LiveAlert("Old notice", routeIds = setOf("r-cbe"), start = 1, end = 999),
            ),
        )
        val live = journey.live(timetable(), feed)
        assertEquals(listOf("Upfield line: buses replace trains", "Lift out of order at Town Hall"), live.alerts.map { it.header })
        assertEquals("2 service alerts", live.summary)
        assertEquals(LiveLevel.LATE, live.level)
    }

    @Test
    fun `replacement buses are named and coloured`() {
        val tt = timetable(busLine = true)
        assertEquals(listOf("Upfield replacement bus"), journey.replacementBuses(tt))
        assertTrue(tt.isBus(journey.rides[1]))
        assertFalse(tt.isBus(journey.rides[0]))
        assertTrue(journey.replacementBuses(timetable()).isEmpty())
    }

    @Test
    fun `favourites round trip, newest first, no repeats`() {
        var list = Favourites.add(emptyList(), Favourite("Westall", "Upfield"))
        list = Favourites.add(list, Favourite("Upfield", "Westall"))
        list = Favourites.add(list, Favourite("westall station", "UPFIELD"))
        assertEquals(listOf(Favourite("westall station", "UPFIELD"), Favourite("Upfield", "Westall")), list)
        assertEquals(list, Favourites.decode(Favourites.encode(list)))
        assertTrue(Favourites.contains(list, "Westall", "Upfield"))
        assertEquals(listOf(Favourite("Upfield", "Westall")), Favourites.remove(list, Favourite("Westall", "Upfield")))
        assertEquals(emptyList(), Favourites.decode("junk\n\t\n"))
    }

    // A tiny protobuf writer, to build feeds the way the portal sends them.
    private fun varint(v0: Long): ByteArray {
        var v = v0
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) { out.write(b); return out.toByteArray() }
            out.write(b or 0x80)
        }
    }
    private fun int(field: Int, v: Long) = varint((field shl 3).toLong()) + varint(v)
    private fun msg(field: Int, vararg body: ByteArray): ByteArray {
        val b = body.fold(ByteArray(0)) { a, x -> a + x }
        return varint(((field shl 3) or 2).toLong()) + varint(b.size.toLong()) + b
    }
    private fun s(field: Int, t: String) = msg(field, t.toByteArray())

    @Test
    fun `reads trip updates and alerts from the protobuf feed`() {
        fun stu(stop: String, arr: Long?, dep: Long?): ByteArray {
            var b = s(4, stop)
            if (arr != null) b += msg(2, int(1, arr))
            if (dep != null) b += msg(3, int(1, dep))
            return msg(2, b)
        }
        val tu1 = msg(3, msg(1, s(1, "ufd1")), stu("FSS-P5", 120, 180), stu("UFD", -30, null))
        val tu2 = msg(3, msg(1, s(1, "cbe1"), int(4, 3)))
        val tu3 = msg(3, msg(1, s(1, "x9")), int(5, 60))
        fun tr(t: String, lang: String) = msg(1, s(1, t), s(2, lang))
        val al = msg(
            5,
            msg(1, int(1, 100), int(2, 200)),
            msg(5, s(2, "r-ufd")),
            msg(5, s(5, "FSS")),
            msg(10, tr("Bonjour", "fr"), tr("Buses replace trains", "en")),
            msg(11, tr("Between Upfield and Coburg", "")),
        )
        val body = msg(1, s(1, "2.0")) + msg(2, s(1, "e1"), tu1) + msg(2, tu2) + msg(2, tu3) + msg(2, al)
        val f = LiveFeedReader.read(body, fetchedAt = 150)
        assertEquals(TripDelay(mapOf("FSS-P5" to 180, "UFD" to -30), 180), f.delays["ufd1"])
        assertEquals(60, f.delays["x9"]?.next)
        assertTrue("cbe1" in f.cancelled && "cbe1" !in f.delays)
        assertEquals(
            listOf(LiveAlert("Buses replace trains", "Between Upfield and Coburg", setOf("r-ufd"), setOf("FSS"), 100, 200)),
            f.alerts,
        )
        with(LiveFeedReader) {
            val both = f + LiveFeed(200, cancelled = setOf("z"))
            assertEquals(200, both.fetchedAt)
            assertEquals(setOf("cbe1", "z"), both.cancelled)
        }
        kotlin.test.assertFailsWith<LiveFeedReader.FeedError> { LiveFeedReader.read(byteArrayOf(0x0A, 0x05, 1)) }
    }

    @Test
    fun `live times move late trains and drop cancelled ones so the planner routes around them`() {
        // A second Upfield train at 08:50, so a late Cranbourne train still has a way on.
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
            Connection(0, 1, hm(8, 0), hm(8, 30), 0, fromPlatform = "1", toPlatform = "3"),
            Connection(2, 3, hm(8, 40), hm(9, 10), 1),
            Connection(2, 3, hm(8, 50), hm(9, 20), 2),
        )
        val tt = Timetable(stations, trips, conns, listOf(Footpath(1, 2, 240))).apply {
            stopStation = mapOf("WTL" to 0, "THL" to 1, "FSS" to 2, "UFD" to 3)
        }
        // On time: the 08:40 Upfield train.
        assertEquals(hm(9, 10), Planner(tt).fastest(0, 3, hm(7, 55))!!.arrival)

        // Cranbourne train 8 min late: the 08:40 can't be made, so the planner takes the 08:50.
        val late = LiveFeed(0, delays = mapOf("cbe1" to TripDelay(next = 480)))
        val liveTt = tt.withLive(late)
        val j = Planner(liveTt).fastest(0, 3, hm(7, 55))!!
        assertEquals(hm(9, 20), j.arrival)
        val first = j.legs.first() as Leg.Ride
        assertEquals(hm(8, 8), first.start)
        assertEquals(hm(8, 38), first.end)
        assertEquals("1" to "3", liveTt.platforms(first))
        // Planned on live times: nothing is missed and the delay isn't added twice.
        val live = j.live(liveTt, late, timesAreLive = true)
        assertFalse(live.missedChange)
        assertEquals(hm(9, 20), live.liveArrival)
        assertEquals("Running about 8 min late", live.legs[0].note)

        // The 08:40 cancelled instead: it's gone from the live timetable.
        val gone = tt.withLive(LiveFeed(0, cancelled = setOf("ufd1")))
        assertEquals(2, gone.connections.size)
        assertEquals(hm(9, 20), Planner(gone).fastest(0, 3, hm(7, 55))!!.arrival)

        // A delay given at one stop holds from there on; an early running train doesn't leave early.
        val early = tt.withLive(LiveFeed(0, delays = mapOf("ufd1" to TripDelay(byStop = mapOf("UFD" to 300), next = -120))))
        val c = early.connections.first { it.trip == 1 }
        assertEquals(hm(8, 40), c.departure)
        assertEquals(hm(9, 15), c.arrival)

        // No live delays: the same timetable back.
        assertTrue(tt.withLive(LiveFeed(0)) === tt)
    }

    @Test
    fun `reads train positions from the vehicle feed`() {
        fun f32(field: Int, v: Float): ByteArray {
            val bits = v.toRawBits()
            return varint(((field shl 3) or 5).toLong()) +
                byteArrayOf(bits.toByte(), (bits shr 8).toByte(), (bits shr 16).toByte(), (bits shr 24).toByte())
        }
        val v1 = msg(
            4,
            msg(1, s(1, "ufd1"), s(5, "r-ufd")),
            msg(2, f32(1, -37.75f), f32(2, 144.95f), f32(3, 180f)),
            int(5, 1_700_000_000),
            msg(8, s(1, "veh9"), s(2, "123M-456M")),
        )
        val noPosition = msg(4, msg(1, s(1, "x")))
        val body = msg(2, s(1, "e1"), v1) + msg(2, noPosition)
        val f = LiveFeedReader.read(body, fetchedAt = 5)
        assertEquals(1, f.vehicles.size)
        val v = f.vehicles[0]
        assertEquals("ufd1", v.tripId)
        assertEquals("r-ufd", v.routeId)
        assertEquals(-37.75, v.lat, 1e-5)
        assertEquals(144.95, v.lon, 1e-4)
        assertEquals(180f, v.bearing)
        assertEquals("123M-456M", v.label)
        assertEquals(1_700_000_000, v.timestamp)
        with(LiveFeedReader) { assertEquals(2, (f + f).vehicles.size) }

        // On the map of the Westall to Upfield trip: the Upfield train is yours, other Upfield
        // line trains show too, trains on other lines don't.
        fun at(trip: String, route: String) = Vehicle(trip, route, -37.8, 145.0)
        val feed = LiveFeed(0, vehicles = listOf(at("ufd1", "r-ufd"), at("ufd7", "r-ufd"), at("sun3", "r-sun"), at("cbe1", "")))
        assertEquals(
            listOf("ufd1" to true, "ufd7" to false, "cbe1" to true),
            journey.liveTrains(timetable(), feed).map { (v, own) -> v.tripId to own },
        )
    }
}
