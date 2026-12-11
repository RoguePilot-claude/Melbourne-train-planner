package au.trainplanner.gtfs

import au.trainplanner.routing.Interchange
import au.trainplanner.routing.Planner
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
        stop_id,stop_name,stop_lat,stop_lon,location_type,parent_station
        P_UPF,Upfield Railway Station (Upfield),-37.66,144.94,1,
        UPF1,Upfield Railway Station (Upfield),-37.66,144.94,0,P_UPF
        P_MCE,Melbourne Central Railway Station (Melbourne City),-37.81,144.96,1,
        MCE1,Melbourne Central Railway Station (Melbourne City),-37.81,144.96,0,P_MCE
        P_FSS,Flinders Street Railway Station (Melbourne City),-37.82,144.97,1,
        FSS4,Flinders Street Railway Station (Melbourne City),-37.82,144.97,0,P_FSS
        P_SLB,State Library Station (Melbourne City),-37.81,144.96,1,
        SLB1,State Library Station (Melbourne City),-37.81,144.96,0,P_SLB
        P_THL,Town Hall Station (Melbourne City),-37.81,144.97,1,
        THL1,Town Hall Station (Melbourne City),-37.81,144.97,0,P_THL
        P_WTL,Westall Railway Station (Clayton South),-37.94,145.14,1,
        WTL1,Westall Railway Station (Clayton South),-37.94,145.14,0,P_WTL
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
}
