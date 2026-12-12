package au.trainplanner.routing

import kotlin.math.abs

/** How late one trip is running, from the live Trip Updates feed. Positive is late. */
data class TripDelay(
    /** The delay at each stop the feed gave one for, by GTFS stop id. */
    val byStop: Map<String, Int> = emptyMap(),
    /** The first delay the feed gave (the next stop, as passed stops drop off), if any. */
    val next: Int? = null,
)

/** A disruption notice from the live Service Alerts feed. Times are epoch seconds, 0 = open. */
data class LiveAlert(
    val header: String,
    val description: String = "",
    val routeIds: Set<String> = emptySet(),
    val stopIds: Set<String> = emptySet(),
    val start: Long = 0,
    val end: Long = 0,
) {
    fun activeAt(epochSeconds: Long): Boolean =
        (start == 0L || epochSeconds >= start) && (end == 0L || epochSeconds <= end)
}

/** Where a train is now, from the live Vehicle Positions feed. */
data class Vehicle(
    val tripId: String,
    val routeId: String = "",
    val lat: Double,
    val lon: Double,
    /** Degrees clockwise from north, if given. */
    val bearing: Float? = null,
    /** The train's own label, such as its car numbers, if given. */
    val label: String = "",
    /** When the position was taken (epoch seconds), 0 if not given. */
    val timestamp: Long = 0,
)

/** What the live feeds said, read at [fetchedAt] (epoch seconds). Trips are keyed by GTFS trip id. */
data class LiveFeed(
    val fetchedAt: Long,
    val delays: Map<String, TripDelay> = emptyMap(),
    val cancelled: Set<String> = emptySet(),
    val alerts: List<LiveAlert> = emptyList(),
    val vehicles: List<Vehicle> = emptyList(),
)

/** How one leg is running. */
enum class LiveLevel { NONE, ON_TIME, LATE, PROBLEM }

data class LegLive(val note: String = "", val level: LiveLevel = LiveLevel.NONE)

/** Live news for one option: a note for each leg, a one-line summary and any alerts. */
data class OptionLive(
    val legs: List<LegLive>,
    val summary: String,
    val level: LiveLevel,
    val cancelled: Boolean,
    val missedChange: Boolean,
    /** When you would get there going by the live delays, or null if nothing is known. */
    val liveArrival: Seconds?,
    val alerts: List<LiveAlert>,
)

/** The GTFS trip ids behind a router trip ("a+b" for a train that carries on, "@prev" for yesterday's). */
fun realtimeTripIds(gtfsId: String): List<String> = gtfsId.removeSuffix("@prev").split('+')

private fun minutes(seconds: Int) = (abs(seconds) + 30) / 60

/**
 * This timetable with the live feed applied: cancelled trains taken out and every hop of a
 * late train moved by its delay, so the router plans around them. A delay holds from the
 * stop it was given for until the next one given; a train doesn't leave before its timetable
 * time, and a hop never leaves before the one before it arrives.
 */
fun Timetable.withLive(feed: LiveFeed): Timetable {
    if (feed.delays.isEmpty() && feed.cancelled.isEmpty()) return this
    val out = ArrayList<Connection>(connections.size)
    for ((t, trip) in trips.withIndex()) {
        val ids = realtimeTripIds(trip.gtfsId)
        val hops = tripConnections[t]
        if (hops.isEmpty()) continue
        // Station to delay, for each part of the train.
        val atStation = ids.map { id ->
            feed.delays[id]?.let { d -> d.byStop.mapNotNull { (stop, s) -> stopStation[stop]?.let { it to s } }.toMap() to d.next }
        }
        var current: Int? = null
        var lastArrival = Int.MIN_VALUE
        var partSeen = -1
        for (ci in hops) {
            val c = connections[ci]
            val part = trip.parts.indexOfLast { it.startsAt <= c.departure }.coerceAtLeast(0).coerceAtMost(ids.size - 1)
            if (ids[part] in feed.cancelled) continue
            val info = atStation.getOrNull(part)
            if (part != partSeen) {
                partSeen = part
                current = info?.second
            }
            info?.first?.get(c.from)?.let { current = it }
            val dep = maxOf(c.departure + maxOf(0, current ?: 0), lastArrival)
            val arrDelay = info?.first?.get(c.to) ?: current ?: 0
            val arr = maxOf(c.arrival + arrDelay, dep)
            info?.first?.get(c.to)?.let { current = it }
            lastArrival = arr
            out.add(if (dep == c.departure && arr == c.arrival) c else c.copy(departure = dep, arrival = arr))
        }
    }
    return Timetable(stations, trips, out, footpathsFrom.flatMap { it }, minChangeSeconds, lineColors).also {
        it.stopStation = stopStation
        it.routeLine = routeLine
    }
}

/**
 * Live train positions for this journey's map: each train, and whether it is one you ride on.
 * The other trains shown are those on the lines the journey uses.
 */
fun Journey.liveTrains(tt: Timetable, feed: LiveFeed): List<Pair<Vehicle, Boolean>> {
    val own = HashSet<String>()
    val lines = HashSet<String>()
    for (leg in legs) {
        if (leg !is Leg.Ride) continue
        own.addAll(realtimeTripIds(tt.trips[leg.trip].gtfsId))
        for ((line, _) in tt.rideSegments(leg)) lines.add(line)
    }
    return feed.vehicles.mapNotNull { v ->
        when {
            v.tripId in own -> v to true
            tt.routeLine[v.routeId]?.let { it in lines } == true -> v to false
            else -> null
        }
    }
}

/**
 * Applies the live feed to this journey: each train's delay where you board and get off,
 * cancelled trains, changes the delays make you miss, and alerts about its lines and stations.
 * With [timesAreLive] the journey was planned on [withLive] times, so its times already
 * include the delays: they are not added again, and the router has already left out changes
 * that no longer work.
 */
fun Journey.live(tt: Timetable, feed: LiveFeed, timesAreLive: Boolean = false): OptionLive {
    val legNotes = ArrayList<LegLive>()
    var cancelled = false
    var missed = false
    var known = false
    var readyAt: Seconds? = null // when you are ready to board the next leg, live
    var lastRideIndex = -1
    var lastArrDelay: Int? = null
    val alertLines = HashSet<String>()
    val alertStations = HashSet<Int>()

    fun delayAt(ids: List<String>, part: Int, station: Int): Int? {
        val d = ids.getOrNull(part)?.let { feed.delays[it] } ?: ids.firstNotNullOfOrNull { feed.delays[it] } ?: return null
        val atStop = d.byStop.entries.firstOrNull { tt.stopStation[it.key] == station }?.value
        return atStop ?: d.next
    }

    for ((i, leg) in legs.withIndex()) {
        alertStations.add(leg.from)
        alertStations.add(leg.to)
        when (leg) {
            is Leg.Walk -> {
                readyAt = maxOf(readyAt ?: leg.start, leg.start) + (leg.end - leg.start)
                legNotes.add(LegLive())
            }
            is Leg.Ride -> {
                for ((line, _) in tt.rideSegments(leg)) alertLines.add(line)
                val trip = tt.trips[leg.trip]
                val ids = realtimeTripIds(trip.gtfsId)
                val part = trip.parts.indexOfLast { it.startsAt <= leg.start }.coerceAtLeast(0)
                val isCancelled = ids.any { it in feed.cancelled }
                val depDelay = delayAt(ids, part, leg.from)
                val arrPart = trip.parts.indexOfLast { it.startsAt < leg.end }.coerceAtLeast(part)
                val arrDelay = delayAt(ids, arrPart, leg.to) ?: depDelay
                val departs = leg.start + if (timesAreLive) 0 else maxOf(0, depDelay ?: 0)
                val change = if (i > 0 && legs[i - 1] is Leg.Ride) tt.minChangeSeconds[leg.from] else 0
                val missThis = !timesAreLive && !isCancelled && readyAt != null && readyAt + change > departs && lastRideIndex >= 0
                val note = when {
                    isCancelled -> LegLive("Cancelled", LiveLevel.PROBLEM)
                    missThis -> LegLive("You may miss this one: the train before is running late", LiveLevel.PROBLEM)
                    depDelay == null -> LegLive()
                    depDelay >= 60 -> LegLive("Running about ${minutes(depDelay)} min late", LiveLevel.LATE)
                    depDelay <= -60 -> LegLive("Running about ${minutes(depDelay)} min early", LiveLevel.LATE)
                    else -> LegLive("On time", LiveLevel.ON_TIME)
                }
                if (isCancelled || depDelay != null) known = true
                cancelled = cancelled || isCancelled
                missed = missed || missThis
                legNotes.add(note)
                readyAt = leg.end + if (timesAreLive) 0 else (arrDelay ?: 0)
                lastArrDelay = arrDelay
                lastRideIndex = i
            }
        }
    }

    val now = feed.fetchedAt
    val lineRoutes = tt.routeLine.filterValues { it in alertLines }.keys
    val alerts = feed.alerts
        .filter { a -> a.activeAt(now) && (a.routeIds.any { it in lineRoutes } || a.stopIds.any { tt.stopStation[it] in alertStations }) }
        .distinctBy { it.header }

    val liveArrival = if (known) readyAt else null
    val late = if (timesAreLive) lastArrDelay ?: 0 else liveArrival?.let { it - arrival } ?: 0
    val level = when {
        cancelled || missed -> LiveLevel.PROBLEM
        late >= 60 || alerts.isNotEmpty() -> LiveLevel.LATE
        known -> LiveLevel.ON_TIME
        else -> LiveLevel.NONE
    }
    val parts = buildList {
        if (cancelled) add("A train on this trip is cancelled")
        else if (missed) add("Delays may make you miss a change")
        else if (liveArrival != null && late >= 60) add("Arrives about ${liveArrival.toClock()}, ${minutes(late)} min late")
        else if (known) add("Running on time")
        if (alerts.isNotEmpty()) add(if (alerts.size == 1) "1 service alert" else "${alerts.size} service alerts")
    }
    return OptionLive(legNotes, parts.joinToString(". "), level, cancelled, missed, liveArrival, alerts)
}
