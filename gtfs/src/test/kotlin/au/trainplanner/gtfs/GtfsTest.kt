package au.trainplanner.gtfs

import au.trainplanner.routing.Interchange
import au.trainplanner.routing.Planner
import au.trainplanner.routing.describe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GtfsTest {

    // A Friday, so the weekday service runs.
    private val friday = LocalDate.of(2026, 12, 11)

    private val stops = """
        stop_id,stop_name,stop_lat,stop_lon,location_type,parent_station,platform_code
        P_UPF,Upfield Railway Station (Upfield),-37.66,144.94,1,,
        UPF1,Upfield Railway Station (Upfield),-37.66,144.94,0,P_UPF,1
        P_MCE,Melbourne Central Railway Station (Melbourne City),-37.81,144.96,1,,
        MCE1,Melbourne Central Railway Station (Melbourne City),-37.81,144.96,0,P_MCE,3
        P_FSS,Flinders Street Railway Station (Melbourne City),-37.82,144.97,1,,
        FSS4,Flinders Street Railway Station (Melbourne City),-37.82,144.97,0,P_FSS,
        P_SLB,State Library Station (Melbourne City),-37.81,144.96,1,,
        SLB1,State Library Station (Melbourne City),-37.81,144.96,0,P_SLB,
        P_THL,Town Hall Station (Melbourne City),-37.81,144.97,1,,
        THL1,Town Hall Station (Melbourne City),-37.81,144.97,0,P_THL,
        P_WTL,Westall Railway Station (Clayton South),-37.94,145.14,1,,
        WTL1,Westall Railway Station (Clayton South),-37.94,145.14,0,P_WTL,
    """.trimIndent()

    private val routes = """
        route_id,agency_id,route_short_name,route_long_name,route_type
        UPF,1,Upfield,"Upfield - City, via Loop",2
        PKM,1,Pakenham,Pakenham - Sunbury,2
    """.trimIndent()

    private val trips = """
        route_id,service_id,trip_id,trip_headsign,direction_id
        UPF,WD,U1,Flinders Street,1
        PKM,WD,P1,Pakenham,0
        PKM,WD,P2,Pakenham,0
        PKM,WD,LATE,Pakenham,0
        PKM,XMAS,X1,Pakenham,0
    """.trimIndent()

    private val stopTimes = """
        trip_id,arrival_time,departure_time,stop_id,stop_sequence
        U1,08:00:00,08:00:00,UPF1,1
        U1,08:23:00,08:23:00,MCE1,2
        U1,08:28:00,08:28:00,FSS4,3
        P1,08:28:00,08:28:00,SLB1,1
        P1,08:30:00,08:30:00,THL1,2
        P1,08:54:00,08:54:00,WTL1,3
        P2,08:34:00,08:34:00,SLB1,1
        P2,08:36:00,08:36:00,THL1,2
        P2,09:00:00,09:00:00,WTL1,3
        LATE,24:20:00,24:20:00,SLB1,1
        LATE,24:22:00,24:22:00,THL1,2
        LATE,24:46:00,24:46:00,WTL1,3
        X1,08:40:00,08:40:00,SLB1,1
        X1,09:04:00,09:04:00,WTL1,2
    """.trimIndent()

    private val calendar = """
        service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
        WD,1,1,1,1,1,0,0,20261201,20261231
        XMAS,0,0,0,0,0,0,0,20261201,20261231
    """.trimIndent()

    private val calendarDates = """
        service_id,date,exception_type
        XMAS,20261225,1
        WD,20261225,2
    """.trimIndent()

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in files) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun innerFeed(): ByteArray = zip(
        mapOf(
            "stops.txt" to stops, "routes.txt" to routes, "trips.txt" to trips,
            "stop_times.txt" to stopTimes, "calendar.txt" to calendar, "calendar_dates.txt" to calendarDates,
        ).mapValues { "﻿${it.value}\n".toByteArray() },
    )

    /** Same layout as the Transport Victoria download: numbered folders with zips inside. */
    private fun victorianZip(): ByteArray {
        val decoy = zip(mapOf("stops.txt" to "stop_id,stop_name\nTRAM1,Some tram stop\n".toByteArray()))
        return zip(mapOf("1/google_transit.zip" to decoy, "2/google_transit.zip" to innerFeed(), "3/google_transit.zip" to decoy))
    }

    private fun load(): InMemoryGtfs = InMemoryGtfs().also { GtfsReader().read(ByteArrayInputStream(victorianZip()), it) }

    @Test
    fun `reads only the metro train folder from the Victorian zip`() {
        val g = load()
        assertEquals(12, g.stops.size)
        assertTrue(g.stops.none { it.id == "TRAM1" })
        assertEquals(14, g.stopTimes.size)
        assertEquals("Upfield - City, via Loop", g.routes.first().longName)
    }

    @Test
    fun `the metro feed can be copied out of the Victorian zip and read on its own`() {
        val out = ByteArrayOutputStream()
        assertTrue(GtfsReader().extractFeedZip(ByteArrayInputStream(victorianZip()), out))
        assertTrue(out.toByteArray().contentEquals(innerFeed()))
        val g = InMemoryGtfs().also { GtfsReader().read(ByteArrayInputStream(out.toByteArray()), it) }
        assertEquals(14, g.stopTimes.size)
        // A plain feed has no numbered folder to copy out.
        assertTrue(!GtfsReader().extractFeedZip(ByteArrayInputStream(innerFeed()), ByteArrayOutputStream()))
    }

    @Test
    fun `plain GTFS zip works too`() {
        val g = InMemoryGtfs().also { GtfsReader().read(ByteArrayInputStream(innerFeed()), it) }
        assertEquals(5, g.trips.size)
    }

    @Test
    fun `csv handles quotes, commas and bom`() {
        val t = CsvTable(StringReader("﻿a,b,c\n1,\"x, \"\"y\"\"\",3\r\n\n4,5,6"))
        val rows = mutableListOf<List<String>>()
        t.forEachRow { rows.add(listOf(it["a"], it["b"], it["c"])) }
        assertEquals(listOf(listOf("1", "x, \"y\"", "3"), listOf("4", "5", "6")), rows)
    }

    @Test
    fun `station names are cleaned and platforms grouped`() {
        val tt = TimetableBuilder.build(load(), friday).timetable
        assertNotNull(tt.stationByName("Flinders Street"))
        assertEquals("Melbourne Central", TimetableBuilder.displayName("Melbourne Central Railway Station (Melbourne City)"))
        assertEquals(tt.stations.size, tt.stations.map { it.name }.distinct().size)
    }

    @Test
    fun `end to end plan with walking links from the default list`() {
        val build = TimetableBuilder.build(load(), friday)
        val tt = build.timetable
        // North Melbourne and Arden are not in this tiny sample, so that link is reported.
        assertTrue(build.warnings.any { "North Melbourne" in it })
        val upfield = tt.stationByName("Upfield")!!.index
        val westall = tt.stationByName("Westall")!!.index
        val planner = Planner(tt)

        val fastest = assertNotNull(planner.fastest(upfield, westall, 7 * 3600 + 55 * 60))
        assertEquals(8 * 3600 + 54 * 60, fastest.arrival)

        val viaFlinders = Interchange(tt.stationByName("Flinders Street")!!.index, tt.stationByName("Town Hall")!!.index)
        val slower = assertNotNull(planner.via(upfield, westall, 7 * 3600 + 55 * 60, viaFlinders))
        assertEquals(9 * 3600, slower.arrival)
    }

    @Test
    fun `platform numbers come from platform_code`() {
        val tt = TimetableBuilder.build(load(), friday).timetable
        val upfield = tt.stationByName("Upfield")!!.index
        val flinders = tt.stationByName("Flinders Street")!!.index
        val trip = tt.trips.indexOfFirst { it.gtfsId == "U1" }
        val ride = au.trainplanner.routing.Leg.Ride(upfield, flinders, 8 * 3600, 8 * 3600 + 28 * 60, trip = trip, stops = 2)
        // Upfield has platform 1; Flinders Street's stop has no number in this sample.
        assertEquals("1" to null, tt.platforms(ride))
        assertEquals("3", TimetableBuilder.platformFromName("Melbourne Central Station Platform 3", null))
        assertEquals("2A", TimetableBuilder.platformFromName("Southern Cross platform 2A", null))
        assertEquals("7", TimetableBuilder.platformFromName("Southern Cross Platform 2A", "7"))
        assertEquals(null, TimetableBuilder.platformFromName("Flinders Street Station", null))
    }

    @Test
    fun `calendar exceptions swap the Christmas Day service`() {
        val tt = TimetableBuilder.build(load(), LocalDate.of(2026, 12, 25)).timetable
        val ids = tt.trips.map { it.gtfsId }.toSet()
        assertTrue("X1" in ids)
        assertTrue("P1" !in ids)
    }

    @Test
    fun `trips after midnight show up on the next day`() {
        val tt = TimetableBuilder.build(load(), LocalDate.of(2026, 12, 12)).timetable // Saturday
        val late = tt.trips.single { it.gtfsId == "LATE@prev" }
        val first = tt.connections.first { it.trip == late.index }
        assertEquals(20 * 60, first.departure)
    }

    @Test
    fun `in-seat transfers make one train, so staying on board through Town Hall is not a change`() {
        // Metro Tunnel style: the feed splits one train into a Cranbourne trip ending at Town
        // Hall and a Sunbury trip starting there, joined by a transfer_type 4 row.
        val files = mapOf(
            "stops.txt" to stops,
            "routes.txt" to "route_id,route_short_name,route_long_name,route_type\nCBE,Cranbourne,Cranbourne Line,2\nSUY,Sunbury,Sunbury Line,2",
            "trips.txt" to "route_id,service_id,trip_id,trip_headsign\nCBE,WD,C1,West Footscray via Metro Tunnel\nSUY,WD,S1,West Footscray",
            "stop_times.txt" to """
                trip_id,arrival_time,departure_time,stop_id,stop_sequence
                C1,08:00:00,08:00:00,WTL1,1
                C1,08:24:00,08:24:00,THL1,2
                S1,08:24:00,08:25:00,THL1,1
                S1,08:27:00,08:27:00,SLB1,2
            """.trimIndent(),
            "calendar.txt" to calendar,
            "transfers.txt" to "from_stop_id,to_stop_id,from_route_id,to_route_id,from_trip_id,to_trip_id,transfer_type,min_transfer_time\n" +
                "THL1,THL1,CBE,SUY,C1,S1,4,",
        ).mapValues { "${it.value}\n".toByteArray() }
        val gtfs = InMemoryGtfs().also { GtfsReader().read(ByteArrayInputStream(zip(files)), it) }
        assertEquals("C1" to "S1", gtfs.transfers.single().let { it.fromTrip to it.toTrip })

        val tt = TimetableBuilder.build(gtfs, friday).timetable
        assertEquals(listOf("C1+S1"), tt.trips.map { it.gtfsId })
        val j = assertNotNull(
            Planner(tt).fastest(tt.stationByName("Westall")!!.index, tt.stationByName("State Library")!!.index, 7 * 3600 + 55 * 60),
        )
        assertEquals(0, j.changes)
        val segments = tt.rideSegments(j.rides.single()).map { (line, at) -> line to tt.station(at).name }
        assertEquals(listOf("Cranbourne" to "Westall", "Sunbury" to "Town Hall"), segments)
        assertTrue("becomes Sunbury at Town Hall" in j.describe(tt), j.describe(tt))
        assertEquals("West Footscray via Metro Tunnel", tt.headsignFor(j.rides.single()))
        // Boarding at Town Hall is the Sunbury part, with its own headsign.
        val fromTownHall = assertNotNull(
            Planner(tt).fastest(tt.stationByName("Town Hall")!!.index, tt.stationByName("State Library")!!.index, 8 * 3600),
        )
        assertEquals("West Footscray", tt.headsignFor(fromTownHall.rides.single()))
    }

    @Test
    fun `replacement buses are named after their line`() {
        assertEquals("Upfield replacement bus", TimetableBuilder.lineName(GtfsRoute("R", "Replacement Bus", "Upfield Line", 400), "R"))
        assertEquals("Upfield", TimetableBuilder.lineName(GtfsRoute("U", "Upfield", "Upfield Line", 400), "U"))
    }

    @Test
    fun `shapes, line colours and station positions are read for the map`() {
        // Two shapes along the same track (the second has extra points on the straight) and one elsewhere.
        val shapesTxt = """
            shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence
            A,-37.80,144.90,1
            A,-37.80,144.95,2
            A,-37.85,144.95,3
            B,-37.80,144.90,1
            B,-37.80,144.92,2
            B,-37.80,144.95,3
            B,-37.85,144.95,4
            C,-37.70,145.00,2
            C,-37.60,145.00,1
        """.trimIndent()
        val feed = zip(
            mapOf(
                "stops.txt" to """
                    stop_id,stop_name,stop_lat,stop_lon,location_type,parent_station
                    P,Parent Station,,,1,
                    P1,Parent Station,-37.80,144.90,0,P
                    P2,Parent Station,-37.82,144.92,0,P
                    Q,Other Station,-37.85,144.95,1,
                """.trimIndent().toByteArray(),
                "routes.txt" to "route_id,route_short_name,route_long_name,route_type,route_color\nR,Upfield,Upfield Line,2,FFBE00".toByteArray(),
                "trips.txt" to "route_id,service_id,trip_id,trip_headsign\nR,WD,T,Other".toByteArray(),
                "stop_times.txt" to "trip_id,arrival_time,departure_time,stop_id,stop_sequence\nT,08:00:00,08:00:00,P1,1\nT,08:10:00,08:10:00,Q,2".toByteArray(),
                "calendar.txt" to calendar.toByteArray(),
                "shapes.txt" to shapesTxt.toByteArray(),
            ),
        )
        val gtfs = InMemoryGtfs().also { GtfsReader().read(ByteArrayInputStream(feed), it) }
        assertEquals(2, gtfs.shapes.size, "B follows the same track as A")
        assertEquals(3, gtfs.shapes[0].size)
        assertEquals(-37.60, gtfs.shapes[1].first().lat, "points are put in sequence order")

        val tt = TimetableBuilder.build(gtfs, friday, links = emptyList()).timetable
        assertEquals(0xFFFFBE00.toInt(), tt.lineColors["Upfield"])
        val parent = assertNotNull(tt.stationByName("Parent"))
        assertEquals(-37.81, parent.lat, 1e-9, "a station without a position sits between its platforms")
        assertEquals(144.91, parent.lon, 1e-9)
        assertEquals(-37.85, assertNotNull(tt.stationByName("Other")).lat, 1e-9)
    }
}
